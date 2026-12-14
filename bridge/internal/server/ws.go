package server

import (
	"context"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"time"

	"github.com/coder/websocket"

	"agy-android/bridge/internal/artifacts"
	"agy-android/shared/protocol"
)

// writeTimeout bounds one frame write.
const writeTimeout = 15 * time.Second

// tickInterval is how often a subscribed phone gets a monitor_tick.
const tickInterval = 10 * time.Second

// Hub fans frames out to every connected phone.
type Hub struct {
	mu      sync.Mutex
	clients map[*wsClient]struct{}
}

func newHub() *Hub { return &Hub{clients: map[*wsClient]struct{}{}} }

// Emit implements acp.Emitter. A client with no subscription receives
// everything (the normal single-session phone); once it subscribes, it only
// receives frames of the sessions it asked for plus session-less frames and the
// cross-session inbox frames (see globalInboxFrame).
func (h *Hub) Emit(f protocol.ServerFrame) {
	if f.AtMs == 0 {
		f.AtMs = time.Now().UnixMilli()
	}
	for _, c := range h.snapshot() {
		c.enqueue(f)
	}
}

// snapshot copies the connected clients out from under the hub lock.
func (h *Hub) snapshot() []*wsClient {
	h.mu.Lock()
	defer h.mu.Unlock()
	clients := make([]*wsClient, 0, len(h.clients))
	for c := range h.clients {
		clients = append(clients, c)
	}
	return clients
}

// emitSession delivers one session-scoped frame to the phones watching that
// session (plus legacy clients that never subscribe) and, when extra is not
// among them, to extra as well: the sender of a queued prompt has to hear about
// its own queue even if it has not subscribed to that session yet.
func (s *Server) emitSession(f protocol.ServerFrame, extra *wsClient) {
	if f.AtMs == 0 {
		f.AtMs = time.Now().UnixMilli()
	}
	seen := false
	for _, c := range s.hub.snapshot() {
		if c == extra {
			seen = true
			c.push(f)
			continue
		}
		c.enqueue(f)
	}
	if extra != nil && !seen {
		extra.push(f)
	}
}

func (h *Hub) add(c *wsClient) {
	h.mu.Lock()
	h.clients[c] = struct{}{}
	h.mu.Unlock()
}

func (h *Hub) remove(c *wsClient) {
	h.mu.Lock()
	delete(h.clients, c)
	h.mu.Unlock()
}

type wsClient struct {
	srv  *Server
	conn *websocket.Conn
	send chan protocol.ServerFrame

	mu   sync.Mutex
	subs map[string]bool // "source|cid"
	// ticks marks the keys that already have a monitor ticker on this
	// socket, so a phone that re-subscribes (every chat open, every
	// reconnect) does not stack up duplicate pollers.
	ticks map[string]bool
	// syncTicks does the same for the phase-8 external-change watchers.
	syncTicks map[string]bool

	closeOnce sync.Once
	closed    chan struct{}
}

// globalInboxFrame reports whether a frame must reach every phone, even one
// that has subscribed to a different session.
//
// The session list and the approval/question cards are cross-session by
// design: the home screen's badges and the "today" inbox count every source's
// outstanding work, so a phone sitting in chat A still has to learn that
// session B just asked for an approval or had it resolved. These frames are
// metadata only — a card, a resolution marker, a list stamp — never a session's
// text/thought/tool stream, so letting them through costs the phone nothing and
// keeps it from polling.
func globalInboxFrame(typ string) bool {
	switch typ {
	case protocol.ServerSessionsDirty,
		protocol.ServerPermissionRequest,
		protocol.ServerPermissionResolved,
		protocol.ServerQuestion,
		protocol.ServerQuestionResolved:
		return true
	}
	return false
}

// wants reports whether this client should receive f.
func (c *wsClient) wants(f protocol.ServerFrame) bool {
	if len(c.subs) == 0 || f.CID == "" {
		return true // legacy single-session phone, or a session-less frame
	}
	if globalInboxFrame(f.Type) {
		return true
	}
	return c.subs[string(f.Source)+"|"+f.CID]
}

func (c *wsClient) enqueue(f protocol.ServerFrame) {
	c.mu.Lock()
	ok := c.wants(f)
	c.mu.Unlock()
	if !ok {
		return
	}
	c.push(f)
}

// push hands one frame to the writer without any subscription filtering.
func (c *wsClient) push(f protocol.ServerFrame) {
	select {
	case c.send <- f:
	default:
		// Slow consumer: drop the frame rather than stalling the agent.
	}
}

func (c *wsClient) close() {
	c.closeOnce.Do(func() { close(c.closed) })
}

func (s *Server) handleWS(w http.ResponseWriter, r *http.Request) {
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		// The phone is a native app: it sends no Origin header.
		InsecureSkipVerify: true,
		CompressionMode:    websocket.CompressionDisabled,
	})
	if err != nil {
		s.log.Printf("ws: accept failed: %v", err)
		return
	}
	conn.SetReadLimit(4 << 20)

	c := &wsClient{
		srv:       s,
		conn:      conn,
		send:      make(chan protocol.ServerFrame, 256),
		subs:      map[string]bool{},
		ticks:     map[string]bool{},
		syncTicks: map[string]bool{},
		closed:    make(chan struct{}),
	}
	s.hub.add(c)
	s.ensureScanner()
	defer func() {
		s.hub.remove(c)
		c.close()
		_ = conn.CloseNow()
	}()

	// The bridge must survive a phone that walks out of Wi-Fi: reads are only
	// used for upstream commands, and a dropped socket ends this loop while the
	// agent keeps working.
	go s.writeLoop(r.Context(), c)
	s.readLoop(r.Context(), c)
}

func (s *Server) writeLoop(ctx context.Context, c *wsClient) {
	// Greet so the phone knows the channel is alive.
	c.enqueue(protocol.ServerFrame{Type: protocol.ServerHello, AtMs: time.Now().UnixMilli()})
	for {
		select {
		case <-ctx.Done():
			return
		case <-c.closed:
			return
		case f := <-c.send:
			b, err := json.Marshal(f)
			if err != nil {
				continue
			}
			wctx, cancel := context.WithTimeout(ctx, writeTimeout)
			err = c.conn.Write(wctx, websocket.MessageText, b)
			cancel()
			if err != nil {
				c.close()
				return
			}
		}
	}
}

func (s *Server) readLoop(ctx context.Context, c *wsClient) {
	for {
		typ, data, err := c.conn.Read(ctx)
		if err != nil {
			return
		}
		if typ != websocket.MessageText {
			continue
		}
		var frame protocol.ClientFrame
		if err := json.Unmarshal(data, &frame); err != nil {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Error: "无法解析的上行帧: " + err.Error()})
			continue
		}
		s.dispatch(c, frame)
	}
}

func (s *Server) dispatch(c *wsClient, f protocol.ClientFrame) {
	switch f.Type {
	case protocol.ClientSubscribe:
		s.subscribe(c, f)
	case protocol.ClientUnsubscribe:
		s.unsubscribe(c, f)
	case protocol.ClientPrompt:
		if f.Source == "" {
			f.Source = protocol.SourceDesktop
		}
		if !f.Source.Valid() || !artifacts.ValidCID(f.CID) {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, ClientMessageID: f.ClientMessageID, Error: "prompt 缺少合法的 source/cid"})
			return
		}
		// Phase 10 (2A): the desktop app may still own this session without
		// writing anything for minutes (a long thought, a 54-second command).
		// Never issue a second turn then — that is the split-brain the plan
		// calls out — park the message instead and let the queue watcher send
		// it once the desktop has rested. force=true is the user's explicit
		// "send anyway" and goes straight through.
		//
		// Order matters: this gate sits BEFORE guardExternalBusy. That guard
		// fires on a 3s write window while DesktopBusy already calls a 15s
		// write busy, so with the guard first every collision inside 3s raised
		// the old external_busy "send anyway?" card and the phone could never
		// reach the automatic queue — the plan's automatic delivery would be
		// dead exactly where collisions are most common. So any busy verdict
		// (running_step, pending_tool, recent_write) is parked first; only an
		// idle session falls through to the phase-8 guard, whose refresh still
		// catches an older unreconciled desktop write, leaving external_busy
		// the extreme corner it is meant to be. force=true skips both here and
		// keeps guardExternalBusy's own force branch (refresh, then pass).
		if !f.Force && s.cfg.Engine != nil {
			if verdict := s.cfg.Engine.DesktopBusy(f.Source, f.CID); verdict.Busy {
				s.enqueueOnBusy(c, f, verdict.Reason)
				return
			}
		}
		if s.guardExternalBusy(c, f) {
			return
		}
		// Register synchronously (audit A08): a cancel read next lands on
		// this registration even while the goroutine below is still
		// loading attachments, and PromptTurn re-checks before issuing.
		turnID := s.cfg.Engine.RegisterPreparing(f.Source, f.CID)
		if f.ClientMessageID != "" {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerPromptAck, Source: f.Source, CID: f.CID, ClientMessageID: f.ClientMessageID})
		}
		go func() {
			images, err := s.loadImages(f.Images)
			if err != nil {
				s.cfg.Engine.AbandonPreparing(f.Source, f.CID, turnID)
				c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Source: f.Source, CID: f.CID, ClientMessageID: f.ClientMessageID, Error: err.Error()})
				return
			}
			ctx, cancel := context.WithTimeout(context.Background(), 60*time.Minute)
			defer cancel()
			if _, err := s.cfg.Engine.PromptTurn(ctx, f.Source, f.CID, f.Text, images, turnID, f.ClientMessageID); err != nil {
				s.log.Printf("ws: prompt on %s/%s failed: %v", f.Source, f.CID, err)
				c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Source: f.Source, CID: f.CID, ClientMessageID: f.ClientMessageID, Error: err.Error()})
			}
		}()
	case protocol.ClientSteer:
		if !f.Source.Valid() || !artifacts.ValidCID(f.CID) {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, ClientMessageID: f.ClientMessageID, Error: "steer 缺少合法的 source/cid"})
			return
		}
		if s.guardExternalBusy(c, f) {
			return
		}
		if err := s.cfg.Engine.SteerWithClientID(context.Background(), f.Source, f.CID, f.Text, f.ClientMessageID); err != nil {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Source: f.Source, CID: f.CID, ClientMessageID: f.ClientMessageID, Error: err.Error()})
		} else if f.ClientMessageID != "" {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerPromptAck, Source: f.Source, CID: f.CID, ClientMessageID: f.ClientMessageID})
		}
	case protocol.ClientCancel:
		if !f.Source.Valid() || !artifacts.ValidCID(f.CID) {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Error: "cancel 缺少合法的 source/cid"})
			return
		}
		go func() {
			if err := s.cfg.Engine.Cancel(context.Background(), f.Source, f.CID); err != nil {
				c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Source: f.Source, CID: f.CID, Error: err.Error()})
			}
		}()
	case protocol.ClientCancelQueued:
		s.cancelQueued(c, f)
	case protocol.ClientPermissionReply:
		if err := s.cfg.Engine.ResolvePermission(f.Source, f.CID, f.RequestID, f.OptionID); err != nil {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Source: f.Source, CID: f.CID, Error: err.Error()})
		}
	case protocol.ClientQuestionReply:
		if err := s.cfg.Engine.ResolveQuestion(f.Source, f.CID, f.RequestID, f.Answers, f.ItemAnswers); err != nil {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Source: f.Source, CID: f.CID, Error: err.Error()})
		}
	default:
		c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Error: "未知的上行帧类型: " + f.Type})
	}
}

func (s *Server) subscribe(c *wsClient, f protocol.ClientFrame) {
	if !f.Source.Valid() || !artifacts.ValidCID(f.CID) {
		c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Error: "subscribe 缺少合法的 source/cid"})
		return
	}
	key := string(f.Source) + "|" + f.CID
	c.mu.Lock()
	c.subs[key] = true
	c.mu.Unlock()

	// Re-push everything the phone may have missed while it was away.
	perms, questions := s.cfg.Engine.Pending(f.Source, f.CID)
	for i := range perms {
		p := perms[i]
		c.enqueue(protocol.ServerFrame{Type: protocol.ServerPermissionRequest, Source: f.Source, CID: f.CID, Permission: &p})
	}
	for i := range questions {
		q := questions[i]
		c.enqueue(protocol.ServerFrame{Type: protocol.ServerQuestion, Source: f.Source, CID: f.CID, Question: &q})
	}
	// Authoritative set for clients that understand it (audit A07):
	// anything not in this snapshot is no longer outstanding and the
	// phone reconciles its cards against it. Older clients ignore it.
	c.enqueue(protocol.ServerFrame{
		Type: protocol.ServerPendingSnapshot, Source: f.Source, CID: f.CID,
		Permissions: perms, Questions: questions,
	})

	// The session's known config axes (v1.4.1, fix 6.2): replayed on
	// subscribe so a phone that (re)opens the chat on a just-restarted
	// bridge shows the real model/thought instead of empty placeholders.
	// The phone merges, so this can never blank a newer value it holds.
	if cfg, ok := s.cfg.Engine.ConfigSnapshot(f.Source, f.CID); ok {
		c.enqueue(protocol.ServerFrame{
			Type: protocol.ServerSessionConfig, Source: f.Source, CID: f.CID, Config: &cfg,
		})
	}

	// The desktop agent's checklist, when this session already has one: a
	// phone that reconnects mid-turn must see the todo bar without waiting for
	// the next update_steps. Reads the transcript on a cold bridge (a stat
	// plus the appended bytes), so an idle session pays nothing.
	if steps := s.cfg.Engine.Steps(f.Source, f.CID); len(steps) > 0 {
		c.enqueue(protocol.ServerFrame{
			Type: protocol.ServerStepsUpdate, Source: f.Source, CID: f.CID, Steps: steps,
		})
	}

	// Review fix 3: replay the held desktop-busy queue so a phone whose
	// process restarted can see and cancel its parked messages again.
	// Parked items are re-announced as desktop_busy_queued (older clients
	// rebuild their cards from exactly this, deduped by queueId), then
	// the authoritative queue_snapshot follows (newer clients align by
	// queueId+version, dispatcher-claimed items included as dispatching).
	// Both carry the same snapshot version; the phone ignores whichever
	// of snapshot/events arrives with an older version than it has
	// already applied, so this replay cannot resurrect retired items.
	queuedItems, queueVersion := s.queueSnapshot(key)
	for _, item := range queuedItems {
		if item.State == "dispatching" {
			continue
		}
		c.enqueue(s.stampQueueEpoch(protocol.ServerFrame{
			Type: protocol.ServerDesktopBusyQueued, Source: f.Source, CID: f.CID,
			QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
			Text: item.Text, Images: item.Images, Reason: item.Reason,
			AtMs: item.AtMs, QueueVersion: queueVersion,
		}))
	}
	c.enqueue(s.stampQueueEpoch(protocol.ServerFrame{
		Type: protocol.ServerQueueSnapshot, Source: f.Source, CID: f.CID,
		Queued: queuedItems, QueueVersion: queueVersion,
	}))

	// Immediate monitor snapshot, then a ticker for as long as this socket
	// lives — but only one ticker per key per socket, however often the
	// phone re-subscribes. The phase-8 sync watcher gets the same guard.
	c.mu.Lock()
	needMonitor := !c.ticks[key]
	c.ticks[key] = true
	if c.syncTicks == nil {
		c.syncTicks = map[string]bool{}
	}
	needSync := !c.syncTicks[key]
	c.syncTicks[key] = true
	c.mu.Unlock()
	if needMonitor {
		go s.monitorTicks(c, key, f.Source, f.CID)
	}
	if needSync {
		go s.syncWatcher(c, key, f.Source, f.CID)
	}
}

// unsubscribe drops one subscription (phase 8): the per-key watchers notice
// on their next tick and exit, deleting their own slot flags so a later
// re-subscribe starts fresh goroutines instead of stacking or starving.
func (s *Server) unsubscribe(c *wsClient, f protocol.ClientFrame) {
	if !f.Source.Valid() || !artifacts.ValidCID(f.CID) {
		c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Error: "unsubscribe 缺少合法的 source/cid"})
		return
	}
	key := string(f.Source) + "|" + f.CID
	c.mu.Lock()
	delete(c.subs, key)
	c.mu.Unlock()
}

// historySyncCap is the most messages one history_sync frame may carry.
const historySyncCap = 40

// historySyncFrame builds the capped increment frame shared by the watcher,
// the anti-collision guard and the force path.
func historySyncFrame(src protocol.Source, cid string, added []protocol.Message, totalSeq, lastAssistantAt int64, staleBaseline bool) protocol.ServerFrame {
	msgs := added
	truncated := false
	if len(msgs) > historySyncCap {
		msgs = msgs[len(msgs)-historySyncCap:]
		truncated = true
	}
	return protocol.ServerFrame{
		Type: protocol.ServerHistorySync, Source: src, CID: cid,
		Messages: msgs, TotalSeq: totalSeq, LastAssistantAt: lastAssistantAt,
		// Truncated stays honest even on a stale baseline: a client that does
		// not know the bit must pull the rest rather than merge a tail. A
		// client that does know it replaces the conversation wholesale.
		Truncated:     truncated,
		StaleBaseline: staleBaseline,
	}
}

// historySyncFrame builds the capped increment frame and stamps the numbering
// version, so the phone can rebuild a session whose Seq it did not produce.
// A nil engine means "no version known" (0).
func (s *Server) historySyncFrame(src protocol.Source, cid string, added []protocol.Message, totalSeq, lastAssistantAt int64, staleBaseline bool) protocol.ServerFrame {
	f := historySyncFrame(src, cid, added, totalSeq, lastAssistantAt, staleBaseline)
	if s.cfg.Engine != nil {
		f.TimelineVersion = s.cfg.Engine.TimelineVersion(src, cid)
		// The checklist rides along: an update_steps the desktop app ran while
		// the phone was watching arrives as a transcript row, and this is the
		// frame that carries it. Absent means "nothing to add" — the phone
		// keeps whatever it already has.
		f.Steps = s.cfg.Engine.Steps(src, cid)
	}
	return f
}

// guardExternalBusy is the phase-8 anti-collision soft stop. It reports
// whether the frame was held back: the host wrote inside the 3s window, the
// bridge synced that write to the phone first, and external_busy carries the
// draft home. force=true (or an idle host) always passes, after refreshing
// any pending external change so the prompt runs on a fresh worker.
func (s *Server) guardExternalBusy(c *wsClient, f protocol.ClientFrame) bool {
	if s.cfg.Engine == nil {
		return false
	}
	if f.Force {
		// force skips the soft stop, never the reconciliation: if the
		// refresh itself fails, hold the prompt and say so instead of
		// generating from a worker known to be stale.
		added, total, last, changed, stale, err := s.cfg.Engine.RefreshIfExternalChanged(context.Background(), f.Source, f.CID)
		if err != nil {
			c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Source: f.Source, CID: f.CID, ClientMessageID: f.ClientMessageID,
				Error: "同步桌面端最新内容失败，未发送: " + err.Error()})
			return true
		}
		if changed {
			s.hub.Emit(s.historySyncFrame(f.Source, f.CID, added, total, last, stale))
		}
		return false
	}
	if !s.cfg.Engine.ExternalActiveRecently(f.Source, f.CID, 3*time.Second) {
		// Idle for >3s is not "fresh": an older desktop write may still
		// be unreconciled (the watcher polls; it may not have run yet).
		// The 3s window is a collision hint, not a freshness proof —
		// refresh whenever the disk has actually moved, then still pass.
		if s.cfg.Engine.ExternalChanged(f.Source, f.CID) {
			if added, total, last, changed, stale, err := s.cfg.Engine.RefreshIfExternalChanged(context.Background(), f.Source, f.CID); err == nil && changed {
				s.hub.Emit(s.historySyncFrame(f.Source, f.CID, added, total, last, stale))
			}
		}
		return false
	}
	if added, total, last, changed, stale, err := s.cfg.Engine.RefreshIfExternalChanged(context.Background(), f.Source, f.CID); err == nil && changed {
		s.hub.Emit(s.historySyncFrame(f.Source, f.CID, added, total, last, stale))
	}
	c.enqueue(protocol.ServerFrame{
		Type: protocol.ServerExternalBusy, Source: f.Source, CID: f.CID, ClientMessageID: f.ClientMessageID,
		Text: f.Text, Error: "电脑端刚刚有新输出，已同步最新回复；确认继续发送吗？",
	})
	return true
}

// syncDebouncer coalesces a burst of desktop writes: due once the signature
// has rested for the debounce window, or forced once the first sighting is
// older than the max delay, so a long tool chain still surfaces in time.
type syncDebouncer struct {
	first      time.Time
	lastChange time.Time
	seen       transcriptStamp
	hasSeen    bool
}

func (d *syncDebouncer) reset() {
	*d = syncDebouncer{}
}

func (d *syncDebouncer) observe(now time.Time, sig transcriptStamp, hasSig bool, debounce, maxDelay time.Duration) bool {
	if d.first.IsZero() {
		d.first = now
	}
	if hasSig {
		if !d.hasSeen || sig != d.seen {
			d.seen = sig
			d.hasSeen = true
			d.lastChange = now
		}
	} else if d.lastChange.IsZero() {
		d.lastChange = d.first
	}
	if maxDelay > 0 && now.Sub(d.first) >= maxDelay {
		return true
	}
	if debounce <= 0 {
		return true
	}
	return now.Sub(d.lastChange) >= debounce
}

// transcriptStamp is one transcript's (mtimeMs,size) identity for the
// watcher debouncer and the list scanner.
type transcriptStamp struct {
	source  protocol.Source
	cid     string
	mtimeMs int64
	size    int64
}

func (s *Server) stampOf(src protocol.Source, cid string) (transcriptStamp, bool) {
	if s.cfg.GenDir == "" {
		return transcriptStamp{}, false
	}
	dir := filepath.Join(s.cfg.GenDir, src.DirName(), "brain", cid, ".system_generated", "logs")
	// The same file the reader follows (full preferred), so the debouncer and
	// the read channel can never disagree about what "the file" is.
	st, err := os.Stat(filepath.Join(dir, "transcript_full.jsonl"))
	if err != nil {
		if st, err = os.Stat(filepath.Join(dir, "transcript.jsonl")); err != nil {
			return transcriptStamp{}, false
		}
	}
	return transcriptStamp{source: src, cid: cid, mtimeMs: st.ModTime().UnixMilli(), size: st.Size()}, true
}

// syncWatcher polls one subscribed session every syncPoll: a light stat
// first, a debounced refresh once the desktop burst rests, then one capped
// history_sync. It exits on unsubscribe or socket close.
//
// v1.3.1: 250ms poll / 200ms settle / 1s ceiling. What the refresh costs is
// now the appended bytes (a transcript read) rather than a session/close plus
// a full session/load replay, so the desktop app's writes reach the phone
// 300-500ms after they land instead of 6-9s. The frame also carries
// timeline_version so the phone knows which numbering produced its Seq.
func (s *Server) syncWatcher(c *wsClient, key string, src protocol.Source, cid string) {
	defer func() {
		c.mu.Lock()
		delete(c.syncTicks, key)
		c.mu.Unlock()
	}()
	poll := s.syncPoll
	if poll <= 0 {
		poll = 250 * time.Millisecond
	}
	debounce := s.syncDebounce
	if debounce <= 0 {
		debounce = 200 * time.Millisecond
	}
	maxDelay := s.syncMaxDelay
	if maxDelay <= 0 {
		maxDelay = time.Second
	}
	deb := &syncDebouncer{}
	t := time.NewTicker(poll)
	defer t.Stop()
	for {
		select {
		case <-c.closed:
			return
		case <-t.C:
		}
		c.mu.Lock()
		active := c.subs[key]
		c.mu.Unlock()
		if !active {
			return
		}
		if s.cfg.Engine == nil || !s.cfg.Engine.ExternalChanged(src, cid) {
			deb.reset()
			continue
		}
		sig, hasSig := s.stampOf(src, cid)
		now := time.Now()
		// A write that has already rested the debounce window is settled,
		// whichever tick happens to notice it first: waiting for a further
		// sign of stillness would add a whole poll interval to every single
		// write for no reason. A burst keeps refreshing the mtime, so its age
		// stays under the window and the debouncer below still coalesces it.
		rested := hasSig && now.Sub(time.UnixMilli(sig.mtimeMs)) >= debounce
		if !deb.observe(now, sig, hasSig, debounce, maxDelay) && !rested {
			continue
		}
		deb.reset()
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		added, total, last, changed, stale, err := s.cfg.Engine.RefreshIfExternalChanged(ctx, src, cid)
		cancel()
		if err != nil {
			s.log.Printf("ws: external refresh for %s/%s failed: %v", src, cid, err)
			continue
		}
		if !changed {
			continue
		}
		s.hub.Emit(s.historySyncFrame(src, cid, added, total, last, stale))
	}
}

// ensureScanner starts the single shared list scanner (phase 8), once per
// Server however many phones connect.
func (s *Server) ensureScanner() {
	if s.cfg.GenDir == "" || s.cfg.Engine == nil {
		return
	}
	s.scanOnce.Do(func() { go s.scanLoop() })
}

func (s *Server) scanLoop() {
	interval := s.scanInterval
	if interval <= 0 {
		interval = 5 * time.Second
	}
	t := time.NewTicker(interval)
	defer t.Stop()
	for range t.C {
		s.scanTick()
	}
}

// scanTranscriptStamps stats every known transcript under genDir/brain.
// Cheap by construction: directory reads plus one stat per session.
func scanTranscriptStamps(genDir string) map[string]transcriptStamp {
	out := map[string]transcriptStamp{}
	for _, src := range []protocol.Source{protocol.SourceDesktop} {
		root := filepath.Join(genDir, src.DirName(), "brain")
		ents, err := os.ReadDir(root)
		if err != nil {
			continue
		}
		for _, e := range ents {
			if !e.IsDir() || !artifacts.ValidCID(e.Name()) {
				continue
			}
			st, err := os.Stat(filepath.Join(root, e.Name(),
				".system_generated", "logs", "transcript.jsonl"))
			if err != nil {
				continue
			}
			stamp := transcriptStamp{source: src, cid: e.Name(),
				mtimeMs: st.ModTime().UnixMilli(), size: st.Size()}
			out[string(src)+"|"+e.Name()] = stamp
		}
	}
	return out
}

// scanTick advances the baseline and emits sessions_dirty for sessions whose
// transcript moved past the baseline — never for the phone's own writes
// (mtime at or before the last bridge write), never twice inside 1.5s for
// the same session. The very first tick only primes the baseline.
func (s *Server) scanTick() {
	if s.cfg.Engine == nil {
		return
	}
	stamps := scanTranscriptStamps(s.cfg.GenDir)
	var frames []protocol.ServerFrame
	s.scanMu.Lock()
	if s.scanBaseline == nil {
		s.scanBaseline = map[string]transcriptStamp{}
	}
	if s.scanLastDirty == nil {
		s.scanLastDirty = map[string]time.Time{}
	}
	primed := s.scanPrimed
	s.scanPrimed = true
	now := time.Now()
	// Prune deleted sessions so a later recreation starts from a clean
	// baseline instead of comparing against the dead session's stamp.
	for key := range s.scanBaseline {
		if _, ok := stamps[key]; !ok {
			delete(s.scanBaseline, key)
			delete(s.scanLastDirty, key)
		}
	}
	for key, stamp := range stamps {
		prev, known := s.scanBaseline[key]
		ownWrite := false
		if bw := s.cfg.Engine.LastBridgeWriteAt(stamp.source, stamp.cid); bw > 0 && stamp.mtimeMs <= bw {
			ownWrite = true
		}
		changed := !known || stamp != prev
		// Only a primed, changed, non-own stamp is an event. The baseline
		// advances only when the event is emitted (or definitively
		// suppressed as unchanged/own) — a throttled event keeps its old
		// baseline so the next tick re-offers it instead of losing it.
		if !primed || !changed || ownWrite {
			s.scanBaseline[key] = stamp
			continue
		}
		if stamp.mtimeMs < prev.mtimeMs && known {
			// Clock went backwards (file replaced): treat as seen.
			s.scanBaseline[key] = stamp
			continue
		}
		frame := s.dirtyFrameLocked(key, stamp, now)
		if frame.Type != "" {
			s.scanBaseline[key] = stamp
			frames = append(frames, frame)
		}
	}
	s.scanMu.Unlock()
	for i := range frames {
		if frames[i].Type != "" {
			s.hub.Emit(frames[i])
		}
	}
}

// dirtyFrameLocked builds one sessions_dirty frame under scanMu, throttling
// repeats per session to 1.5s. A throttled repeat yields an empty frame the
// caller drops.
func (s *Server) dirtyFrameLocked(key string, stamp transcriptStamp, now time.Time) protocol.ServerFrame {
	if last, ok := s.scanLastDirty[key]; ok && now.Sub(last) < 1500*time.Millisecond {
		return protocol.ServerFrame{}
	}
	s.scanLastDirty[key] = now
	// Activity is not a reply (audit A17): when no assistant output is
	// known, LastAssistantAt stays 0 (unknown) instead of borrowing the
	// file mtime, which would light the phone's unread dot for user
	// typing and tool churn alike. UpdatedMs still carries the mtime
	// for list ordering.
	lastAssistant := s.cfg.Engine.LastAssistantAt(stamp.source, stamp.cid)
	return protocol.ServerFrame{
		Type: protocol.ServerSessionsDirty, Source: stamp.source, CID: stamp.cid,
		UpdatedMs:       stamp.mtimeMs,
		LastAssistantAt: lastAssistant,
	}
}

func (s *Server) monitorTicks(c *wsClient, key string, src protocol.Source, cid string) {
	defer func() {
		c.mu.Lock()
		delete(c.ticks, key)
		c.mu.Unlock()
	}()
	send := func() bool {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		st := s.cfg.Monitor.Status(ctx, src, cid)
		c.enqueue(protocol.ServerFrame{Type: protocol.ServerMonitorTick, Source: src, CID: cid, Monitor: &st})
		return true
	}
	if !send() {
		return
	}
	t := time.NewTicker(tickInterval)
	defer t.Stop()
	for {
		select {
		case <-c.closed:
			return
		case <-t.C:
			c.mu.Lock()
			active := c.subs[key]
			c.mu.Unlock()
			if !active {
				return
			}
			send()
		}
	}
}
