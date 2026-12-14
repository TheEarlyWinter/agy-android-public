package server

// Phase 10, step 10.5.2 (plan 2A): holding a phone's prompt while the desktop
// app is still working on that session.
//
// The old anti-collision guard only looked at a 3-second transcript write
// window, so a long thought or a long command let the phone's prompt through to
// a second `agy acp` worker and both runs raced on one session. Now a prompt
// that arrives while the desktop is busy (see acp.InspectTranscriptBusy) is
// never issued: it is parked here, the phone is told why, a 1.5s stat poll
// watches the transcript until the desktop has rested, the bridge reloads the
// session (session/close + session/load, so the desktop's final output lands on
// the phone first), and only then does the queued message go out — in FIFO
// order, one turn at a time.

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"strconv"
	"strings"
	"time"

	"agy-android/bridge/internal/artifacts"
	"agy-android/shared/protocol"
)

// Reasons carried by desktop_queue_cleared (protocol.ServerFrame.Reason).
const (
	// QueueReasonDispatched: the queued message has been sent as a normal turn.
	QueueReasonDispatched = "dispatched"
	// QueueReasonCanceled: the phone withdrew it with cancel_queued.
	QueueReasonCanceled = "canceled"
	// QueueReasonTimeout: the desktop never settled inside the deadline.
	QueueReasonTimeout = "timeout"
	// QueueReasonDispatchFailed: the dispatcher claimed the item but the
	// turn never went out (attachment load or prompt failure). Carried by
	// the completion cleared frame so a phone that reconnected mid-
	// dispatch retires its card and gets its words back; the ordinary
	// "dispatched" cleared at claim time already retired the card for
	// phones that stayed connected.
	QueueReasonDispatchFailed = "dispatch_failed"
)

// Outcomes carried by queue_cancel_result (review fix 2). The cancel is
// atomic against dispatch claiming under qmu: exactly one side wins.
const (
	// QueueCancelCanceled: the item was still parked and is now withdrawn.
	// The phone may restore the draft or send a replacement.
	QueueCancelCanceled = "canceled"
	// QueueCancelAlreadyStarted: the dispatcher claimed the item (or it
	// already dispatched). The phone must neither restore nor resend it.
	QueueCancelAlreadyStarted = "already_started"
	// QueueCancelNotFound: this bridge holds no item and no retirement
	// record for the id (never existed, tombstone evicted, or the bridge
	// restarted and lost its in-memory queue). The phone must keep the
	// content and ask the user, never auto-resend.
	QueueCancelNotFound = "not_found"
)

// queueTombstone remembers how a queueId retired so a repeated cancel
// (confirm lost to a disconnect, impatient double-tap, retry after a
// phone restart) gets the same precise outcome instead of not_found.
type queueTombstone struct {
	outcome string
	item    queuedPrompt
}

// queueTombCap bounds the retirement memory (FIFO eviction); far above
// any one session's queued volume inside a bridge lifetime.
const queueTombCap = 1024

// queuedPrompt is one phone message waiting for the desktop app to settle.
// Images holds attachment ids exactly as the prompt frame carried them, so a
// cancel can restore the draft with its pictures.
type queuedPrompt struct {
	QueueID         string
	ClientMessageID string
	Text            string
	Images          []string
	AtMs            int64
	// Reason is the busy verdict that parked it (replayed verbatim in
	// busy_queued frames and snapshots after a reconnect).
	Reason string
	// Key is the owning session queue key, so snapshots can find the
	// in-flight items of one session.
	Key string
	// enqueuedAt is this item's own park instant (monotonic clock), the
	// base of its independent timeout budget (audit A06). Internal only:
	// AtMs above remains the wire timestamp. Items seeded without it fall
	// back to AtMs (see itemEnqueuedAt).
	enqueuedAt time.Time
}

func queueKey(src protocol.Source, cid string) string { return string(src) + "|" + cid }

// newQueueEpoch mints this bridge process's queue incarnation id. It is
// fixed at New() (immutable afterwards, so stamping needs no lock) and
// changes on every restart — the only reliable restart signal, since
// per-session versions restart at 1.
func newQueueEpoch() string {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		return "qep-" + strconv.FormatInt(time.Now().UnixNano(), 16)
	}
	return "qep-" + hex.EncodeToString(b)
}

// stampQueueEpoch marks a queue frame with this incarnation's epoch.
func (s *Server) stampQueueEpoch(f protocol.ServerFrame) protocol.ServerFrame {
	f.QueueEpoch = s.queueEpoch
	return f
}

// newQueueID mints an unguessable id for one queued message.
func newQueueID() string {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		return "q_" + strconv.FormatInt(time.Now().UnixNano(), 16)
	}
	return "q_" + hex.EncodeToString(b)
}

// enqueueOnBusy parks one prompt and tells the session's phones why. It first
// reconciles whatever the desktop already appended, so the strip the phone is
// about to show sits under a current chat instead of a stale one.
func (s *Server) enqueueOnBusy(c *wsClient, f protocol.ClientFrame, reason string) {
	if added, total, last, changed, stale, err := s.cfg.Engine.RefreshIfExternalChanged(context.Background(), f.Source, f.CID); err == nil && changed {
		s.hub.Emit(s.historySyncFrame(f.Source, f.CID, added, total, last, stale))
	}
	item := queuedPrompt{
		QueueID:         newQueueID(),
		ClientMessageID: f.ClientMessageID,
		Text:            f.Text,
		Images:          append([]string(nil), f.Images...),

		Reason: reason,
		Key:    queueKey(f.Source, f.CID),
	}
	key := queueKey(f.Source, f.CID)
	s.qmu.Lock()
	item.enqueuedAt = s.queueNow()
	item.AtMs = item.enqueuedAt.UnixMilli()
	start, version := s.queueParkLocked(key, item)
	// Emit under qmu: mutation order == wire order per client (the push
	// path is non-blocking, so holding the lock across the fan-out
	// cannot stall on a slow consumer). Review fix 3 ordering.
	s.emitSession(s.stampQueueEpoch(protocol.ServerFrame{
		Type: protocol.ServerDesktopBusyQueued, Source: f.Source, CID: f.CID,
		QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
		Text: item.Text, Images: item.Images, Reason: reason,
		QueueVersion: version,
	}), c)
	s.qmu.Unlock()
	s.log.Printf("ws: queued prompt %s on %s/%s (%s)", item.QueueID, f.Source, f.CID, reason)
	if start {
		go s.queueWatcher(key, f.Source, f.CID)
	}
}

// cancelQueued withdraws one queued message (cancel_queued) atomically
// against the dispatcher (review fix 2): under qmu the item is either
// still parked (removed now, outcome canceled), already claimed by the
// dispatcher (already_started), retired earlier (the tombstone repeats
// its outcome, so retries are safe), or unknown (not_found). The
// requester always gets an explicit queue_cancel_result — a transport
// send() succeeding is never treated as the business confirmation — and
// a real withdrawal additionally broadcasts desktop_queue_cleared so
// every watching phone retires its strip.
func (s *Server) cancelQueued(c *wsClient, f protocol.ClientFrame) {
	if !f.Source.Valid() || !artifacts.ValidCID(f.CID) {
		c.enqueue(protocol.ServerFrame{Type: protocol.ServerError, Error: "cancel_queued 缺少合法的 source/cid"})
		return
	}
	key := queueKey(f.Source, f.CID)
	if f.QueueID == "" {
		// Legacy whole-session withdrawal (older clients send no id):
		// no per-item result exists to correlate, the cleared broadcasts
		// below are the whole contract, exactly as before.
		s.qmu.Lock()
		removed, version := s.queueRemoveAllLocked(key)
		for _, item := range removed {
			s.emitSession(s.stampQueueEpoch(protocol.ServerFrame{
				Type: protocol.ServerDesktopQueueCleared, Source: f.Source, CID: f.CID,
				QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
				Reason: QueueReasonCanceled, QueueVersion: version,
			}), c)
		}
		s.qmu.Unlock()
		return
	}
	// Mutate and publish under qmu so the result/cleared frames leave in
	// mutation order relative to every other queue event of the session.
	s.qmu.Lock()
	item, outcome, version, removedNow := s.queueCancelOneLocked(key, f.QueueID)
	c.enqueue(s.stampQueueEpoch(protocol.ServerFrame{
		Type: protocol.ServerQueueCancelResult, Source: f.Source, CID: f.CID,
		QueueID: f.QueueID, ClientMessageID: item.ClientMessageID,
		Text: item.Text, Images: item.Images,
		Reason: outcome, QueueVersion: version,
	}))
	if outcome == QueueCancelCanceled && removedNow {
		s.emitSession(s.stampQueueEpoch(protocol.ServerFrame{
			Type: protocol.ServerDesktopQueueCleared, Source: f.Source, CID: f.CID,
			QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
			Reason: QueueReasonCanceled, QueueVersion: version,
		}), c)
	}
	s.qmu.Unlock()
}

// queueWatcher polls one session's transcript (1.5s stat + tail read) while its
// queue is non-empty. Two consecutive idle verdicts that have also rested for
// the settle window mean the desktop is done; anything still parked is then
// dispatched. Each parked item carries its own wait budget (audit A06): the
// loop head expires only the items whose personal deadline has passed.
//
// Ownership hand-off (audit A02): the watcher may retire only through
// releaseWatcherIfIdle, which checks emptiness and clears qwatch in one
// lock hold. An enqueue racing the retirement either lands before that
// lock (the release sees the item and this watcher keeps ownership) or
// after it (qwatch is already clear, so the enqueue starts a successor).
// A non-empty queue is therefore never left without a watcher, and a
// stale watcher can never delete its successor's ownership.
func (s *Server) queueWatcher(key string, src protocol.Source, cid string) {
	poll := s.queuePoll
	if poll <= 0 {
		poll = 1500 * time.Millisecond
	}
	settle := s.queueSettle
	if settle <= 0 {
		settle = 2500 * time.Millisecond
	}
	timeout := s.queueTimeout
	if timeout <= 0 {
		timeout = 30 * time.Minute
	}
	var idleSince time.Time
	idlePolls := 0
	t := time.NewTicker(poll)
	defer t.Stop()
	for {
		s.expireOverdue(key, src, cid, timeout)
		if s.releaseWatcherIfIdle(key) {
			return
		}
		<-t.C
		if s.queueLen(key) == 0 {
			continue // loop head re-checks under the release lock
		}
		now := s.queueNow()
		if s.cfg.Engine == nil {
			s.forceReleaseWatcher(key)
			return
		}
		if v := s.cfg.Engine.DesktopBusy(src, cid); v.Busy {
			idleSince = time.Time{}
			idlePolls = 0
			continue
		}
		if idleSince.IsZero() {
			idleSince = now
		}
		idlePolls++
		if idlePolls < 2 || now.Sub(idleSince) < settle {
			continue
		}
		// Settled: send what is parked, then look again — a message that
		// arrived while the dispatch was running shares this watcher (the
		// per-key guard keeps it from starting a second one).
		idleSince = time.Time{}
		idlePolls = 0
		s.dispatchQueue(key, src, cid)
	}
}

// dispatchQueue reloads the session (so the desktop's finished output reaches
// the phone before our own turn appends to the same transcript) and then sends
// every parked message in FIFO order. Each message is announced with a
// prompt_ack and a desktop_queue_cleared(dispatched) pair, so the phone retires
// its strip exactly when the turn begins.
func (s *Server) dispatchQueue(key string, src protocol.Source, cid string) {
	if added, total, last, changed, stale, err := s.cfg.Engine.RefreshIfExternalChanged(context.Background(), src, cid); err == nil && changed {
		s.hub.Emit(s.historySyncFrame(src, cid, added, total, last, stale))
	}
	for {
		// Claiming is the atomic boundary (review fix 2): once claimed,
		// a racing cancel_queued answers already_started and can never
		// also withdraw the item the dispatcher is about to send.
		// The ack/dispatched pair is emitted right after the claim with
		// its version+epoch stamp; enqueue/cancel/expire publish under
		// qmu, and the phone additionally tolerates per-item reordering
		// and pulls a snapshot on version gaps (review fix 3).
		item, version, ok := s.claimLive(key, src, cid)
		if !ok {
			return
		}
		turnID := s.cfg.Engine.RegisterPreparing(src, cid)
		if item.ClientMessageID != "" {
			s.emitSession(s.stampQueueEpoch(protocol.ServerFrame{
				Type: protocol.ServerPromptAck, Source: src, CID: cid,
				ClientMessageID: item.ClientMessageID, QueueID: item.QueueID,
			}), nil)
		}
		s.emitSession(s.stampQueueEpoch(protocol.ServerFrame{
			Type: protocol.ServerDesktopQueueCleared, Source: src, CID: cid,
			QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
			Reason: QueueReasonDispatched, QueueVersion: version,
		}), nil)
		images, err := s.loadImages(item.Images)
		if err != nil {
			s.queueFinishDispatchFailed(item.QueueID)
			s.cfg.Engine.AbandonPreparing(src, cid, turnID)
			s.emitSession(protocol.ServerFrame{
				Type: protocol.ServerError, Source: src, CID: cid,
				ClientMessageID: item.ClientMessageID, Error: err.Error(),
			}, nil)
			continue
		}
		ctx, cancel := context.WithTimeout(context.Background(), 60*time.Minute)
		_, perr := s.cfg.Engine.PromptTurn(ctx, src, cid, item.Text, images, turnID, item.ClientMessageID)
		cancel()
		if perr == nil {
			s.queueFinishDispatch(item.QueueID)
		} else {
			s.queueFinishDispatchFailed(item.QueueID)
		}
		if perr != nil {
			s.log.Printf("ws: queued prompt on %s/%s failed: %v", src, cid, perr)
			s.emitSession(protocol.ServerFrame{
				Type: protocol.ServerError, Source: src, CID: cid,
				ClientMessageID: item.ClientMessageID, Error: perr.Error(),
			}, nil)
		}
	}
}

// expireOverdue retires the parked items whose own wait budget has run
// out (audit A06): an error frame per item (the phone can offer "still
// send") plus a cleared frame so the strip cannot outlive the queue. The
// verdict frames carry the held text/images — like the dispatch-finish
// frames — so a phone that missed the broadcast (disconnect, restart)
// recovers the draft from the frame or the cancel tombstone instead of
// losing its words. Items still inside their budget keep their place
// and their original clocks; in-flight items are never touched here.
// Caller must not hold qmu.
func (s *Server) expireOverdue(key string, src protocol.Source, cid string, timeout time.Duration) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	s.expireLocked(key, src, cid, timeout)
}

func (s *Server) expireLocked(key string, src protocol.Source, cid string, timeout time.Duration) {
	items, version := s.queueExpireOverdueLocked(key, timeout, s.queueNow())
	for _, item := range items {
		s.emitSession(s.stampQueueEpoch(protocol.ServerFrame{
			Type: protocol.ServerError, Source: src, CID: cid,
			ClientMessageID: item.ClientMessageID,
			Error:           "电脑端一直没空闲，这条消息没能自动发出，请稍后再试",
		}), nil)
		s.emitSession(s.stampQueueEpoch(protocol.ServerFrame{
			Type: protocol.ServerDesktopQueueCleared, Source: src, CID: cid,
			QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
			Text: item.Text, Images: item.Images,
			Reason: QueueReasonTimeout, QueueVersion: version,
		}), nil)
	}
}

// ---------------------------------------------------------------------------
// queue bookkeeping
// ---------------------------------------------------------------------------

func (s *Server) queueLen(key string) int {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	return len(s.queues[key])
}

func (s *Server) ensureQueueMapsLocked() {
	if s.queues == nil {
		s.queues = map[string][]queuedPrompt{}
	}
	if s.qwatch == nil {
		s.qwatch = map[string]bool{}
	}
	if s.qVersions == nil {
		s.qVersions = map[string]int64{}
	}
	if s.qInFlight == nil {
		s.qInFlight = map[string]queuedPrompt{}
	}
	if s.qTomb == nil {
		s.qTomb = map[string]queueTombstone{}
	}
}

func (s *Server) bumpQueueVersionLocked(key string) int64 {
	s.qVersions[key]++
	return s.qVersions[key]
}

func (s *Server) queueVersionOf(key string) int64 {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	return s.qVersions[key]
}

// queueNow is the queue machinery's clock: the injected test clock when
// set, the wall clock (with its monotonic reading) otherwise. Enqueue
// stamps and expiry checks must share one source (audit A06).
func (s *Server) queueNow() time.Time {
	if s.queueNowFn != nil {
		return s.queueNowFn()
	}
	return time.Now()
}

// itemEnqueuedAt is an item's park instant for budget arithmetic. Items
// seeded before enqueuedAt existed (tests, hand-built fixtures) fall
// back to their wire AtMs so they expire on their stated age instead of
// looking infinitely old.
func itemEnqueuedAt(item queuedPrompt) time.Time {
	if !item.enqueuedAt.IsZero() {
		return item.enqueuedAt
	}
	return time.UnixMilli(item.AtMs)
}

// queueParkLocked appends one item and claims watcher ownership in the
// same lock hold (audit A02). start reports whether the caller must
// launch the watcher goroutine. Caller holds qmu.
func (s *Server) queueParkLocked(key string, item queuedPrompt) (bool, int64) {
	s.ensureQueueMapsLocked()
	s.queues[key] = append(s.queues[key], item)
	start := !s.qwatch[key]
	s.qwatch[key] = true
	return start, s.bumpQueueVersionLocked(key)
}

// releaseWatcherIfIdle retires the session watcher iff the queue is
// empty, clearing ownership in the same lock hold that observed the
// emptiness (audit A02). Returns true when ownership was released and
// the caller must stop; false when items remain (or arrived during the
// check) and this watcher keeps ownership. A successor can only be
// started by an enqueue that observes qwatch already cleared, so a
// stale watcher can never delete a successor's ownership.
func (s *Server) releaseWatcherIfIdle(key string) bool {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	s.ensureQueueMapsLocked()
	if len(s.queues[key]) > 0 {
		return false
	}
	delete(s.qwatch, key)
	delete(s.queues, key)
	return true
}

// forceReleaseWatcher retires the watcher unconditionally (only the
// broken-engine exit uses it): the next enqueue starts a successor
// instead of inheriting a dead watcher.
func (s *Server) forceReleaseWatcher(key string) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	delete(s.qwatch, key)
	if len(s.queues[key]) == 0 {
		delete(s.queues, key)
	}
}

// queueExpireOverdueLocked removes the overdue FIFO prefix: enqueue
// instants are non-decreasing along the queue, so the expirable set is
// always a prefix. Survivors keep their order and their own clocks;
// each expired item gets a timeout tombstone (the idempotent-cancel
// answer after expiry). One version bump per batch, none when idle.
// Caller holds qmu.
func (s *Server) queueExpireOverdueLocked(key string, timeout time.Duration, now time.Time) ([]queuedPrompt, int64) {
	s.ensureQueueMapsLocked()
	items := s.queues[key]
	cut := 0
	for cut < len(items) {
		if now.Sub(itemEnqueuedAt(items[cut])) < timeout {
			break
		}
		cut++
	}
	if cut == 0 {
		return nil, s.qVersions[key]
	}
	expired := append([]queuedPrompt(nil), items[:cut]...)
	if rest := items[cut:]; len(rest) == 0 {
		delete(s.queues, key)
	} else {
		s.queues[key] = append([]queuedPrompt(nil), rest...)
	}
	for _, item := range expired {
		s.recordTombstoneLocked(item.QueueID, QueueReasonTimeout, item)
	}
	return expired, s.bumpQueueVersionLocked(key)
}

// recordTombstoneLocked remembers a retirement outcome (FIFO-capped).
// Re-recording the same id refreshes the item copy but keeps queue order.
func (s *Server) recordTombstoneLocked(queueID, outcome string, item queuedPrompt) {
	if queueID == "" {
		return
	}
	if _, seen := s.qTomb[queueID]; !seen {
		s.qTombOrder = append(s.qTombOrder, queueID)
		for len(s.qTombOrder) > queueTombCap {
			oldest := s.qTombOrder[0]
			s.qTombOrder = s.qTombOrder[1:]
			delete(s.qTomb, oldest)
		}
	}
	s.qTomb[queueID] = queueTombstone{outcome: outcome, item: item}
}

// queueClaimNext atomically moves the FIFO head into the dispatcher's
// in-flight set: from this instant a cancel answers already_started.
func (s *Server) claimLive(key string, src protocol.Source, cid string) (queuedPrompt, int64, bool) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	timeout := s.queueTimeout
	if timeout <= 0 {
		timeout = 30 * time.Minute
	}
	s.expireLocked(key, src, cid, timeout)
	return s.queueClaimNextLocked(key)
}

func (s *Server) queueClaimNext(key string) (queuedPrompt, int64, bool) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	return s.queueClaimNextLocked(key)
}

// queueClaimNextLocked is queueClaimNext for callers already holding qmu.
func (s *Server) queueClaimNextLocked(key string) (queuedPrompt, int64, bool) {
	s.ensureQueueMapsLocked()
	items := s.queues[key]
	if len(items) == 0 {
		return queuedPrompt{}, s.qVersions[key], false
	}
	item := items[0]
	if len(items) == 1 {
		delete(s.queues, key)
	} else {
		s.queues[key] = items[1:]
	}
	s.qInFlight[item.QueueID] = item
	s.recordTombstoneLocked(item.QueueID, QueueCancelAlreadyStarted, item)
	return item, s.bumpQueueVersionLocked(key), true
}

// queueFinishDispatch retires a claimed item whose turn went out and
// notifies the session's phones (review fix round 3): a phone that
// reconnected mid-dispatch holds a dispatching card from the snapshot
// and never saw the claim-time cleared frame, so completion must speak
// for itself — cleared(dispatched) with the bumped version+epoch. For
// phones that stayed connected the card is already gone and the repeat
// frame is a harmless no-op removal.
func (s *Server) queueFinishDispatch(queueID string) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	s.finishDispatchLocked(queueID, QueueReasonDispatched)
}

// queueFinishDispatchFailed is queueFinishDispatch for a claimed item
// whose turn never went out: cleared(dispatch_failed) tells reconnected
// phones to retire the card and hand the words back.
func (s *Server) queueFinishDispatchFailed(queueID string) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	s.finishDispatchLocked(queueID, QueueReasonDispatchFailed)
}

// finishDispatchLocked deletes the in-flight record and publishes the
// completion frame. Caller holds qmu (mutation+publish atomic).
func (s *Server) finishDispatchLocked(queueID, reason string) {
	s.ensureQueueMapsLocked()
	item, ok := s.qInFlight[queueID]
	if !ok {
		return
	}
	delete(s.qInFlight, queueID)
	parts := strings.SplitN(item.Key, "|", 2)
	if len(parts) != 2 {
		return
	}
	version := s.bumpQueueVersionLocked(item.Key)
	s.emitSession(s.stampQueueEpoch(protocol.ServerFrame{
		Type:   protocol.ServerDesktopQueueCleared,
		Source: protocol.Source(parts[0]), CID: parts[1],
		QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
		Text: item.Text, Images: item.Images,
		Reason: reason, QueueVersion: version,
	}), nil)
}

// queueCancelOneLocked is the atomic cancel for callers holding qmu:
// parked -> withdrawn now (removedNow gates the cleared broadcast so a
// tombstone retry does not re-announce), in-flight -> already_started,
// retired earlier -> the tombstone repeats its outcome (idempotent
// retry), unknown -> not_found.
func (s *Server) queueCancelOneLocked(key, queueID string) (queuedPrompt, string, int64, bool) {
	s.ensureQueueMapsLocked()
	items := s.queues[key]
	for i, item := range items {
		if item.QueueID != queueID {
			continue
		}
		if len(items) == 1 {
			delete(s.queues, key)
		} else {
			s.queues[key] = append(items[:i:i], items[i+1:]...)
		}
		s.recordTombstoneLocked(queueID, QueueCancelCanceled, item)
		return item, QueueCancelCanceled, s.bumpQueueVersionLocked(key), true
	}
	if item, ok := s.qInFlight[queueID]; ok {
		return item, QueueCancelAlreadyStarted, s.qVersions[key], false
	}
	if tomb, ok := s.qTomb[queueID]; ok {
		return tomb.item, tomb.outcome, s.qVersions[key], false
	}
	return queuedPrompt{QueueID: queueID}, QueueCancelNotFound, s.qVersions[key], false
}

// queueRemoveAllLocked is the legacy empty-id withdrawal for callers
// holding qmu: everything parked, one version bump for the batch.
func (s *Server) queueRemoveAllLocked(key string) ([]queuedPrompt, int64) {
	s.ensureQueueMapsLocked()
	items := append([]queuedPrompt(nil), s.queues[key]...)
	delete(s.queues, key)
	for _, item := range items {
		s.recordTombstoneLocked(item.QueueID, QueueCancelCanceled, item)
	}
	return items, s.bumpQueueVersionLocked(key)
}

// queueTakeVersioned drains the parked queue (in-flight items are NOT
// touched: the dispatcher owns them) and stamps one version bump.
func (s *Server) queueTakeVersioned(key, outcome string) ([]queuedPrompt, int64) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	return s.queueTakeVersionedLocked(key, outcome)
}

// queueTakeVersionedLocked is queueTakeVersioned for callers holding qmu.
func (s *Server) queueTakeVersionedLocked(key, outcome string) ([]queuedPrompt, int64) {
	s.ensureQueueMapsLocked()
	items := append([]queuedPrompt(nil), s.queues[key]...)
	delete(s.queues, key)
	for _, item := range items {
		s.recordTombstoneLocked(item.QueueID, outcome, item)
	}
	return items, s.bumpQueueVersionLocked(key)
}

func (s *Server) queueTake(key string) []queuedPrompt {
	items, _ := s.queueTakeVersioned(key, QueueReasonTimeout)
	return items
}

// queueSnapshot is the authoritative held set for one session (review
// fix 3): parked items in FIFO order, then dispatcher-claimed ones
// marked dispatching, all stamped with the session's current queue
// version so the phone can order the snapshot against live events.
func (s *Server) queueSnapshot(key string) ([]protocol.QueuedItem, int64) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	s.ensureQueueMapsLocked()
	items := make([]protocol.QueuedItem, 0, len(s.queues[key]))
	for _, item := range s.queues[key] {
		items = append(items, protocol.QueuedItem{
			QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
			Text: item.Text, Images: append([]string(nil), item.Images...),
			Reason: item.Reason, AtMs: item.AtMs, State: "queued",
		})
	}
	for _, item := range s.qInFlight {
		if item.Key != key {
			continue
		}
		items = append(items, protocol.QueuedItem{
			QueueID: item.QueueID, ClientMessageID: item.ClientMessageID,
			Text: item.Text, Images: append([]string(nil), item.Images...),
			Reason: item.Reason, AtMs: item.AtMs, State: "dispatching",
		})
	}
	return items, s.qVersions[key]
}
