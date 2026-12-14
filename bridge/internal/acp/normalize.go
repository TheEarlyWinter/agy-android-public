package acp

import (
	"fmt"
	"strings"
	"sync"

	"agy-android/shared/protocol"
)

// Emitter receives the frames the bridge pushes to the phone.
type Emitter func(protocol.ServerFrame)

// Builder turns the agent's session/update stream into protocol.Message values
// and, when streaming, into the delta frames the phone appends to the chat.
//
// One builder is used for one turn (streaming) or one session/load replay
// (history). Chunk merging: consecutive chunks of the same role extend the same
// message, which is what the UI needs for a smooth Markdown stream.
type Builder struct {
	mu     sync.Mutex
	source protocol.Source
	cid    string
	stream bool
	emit   Emitter

	msgs   []protocol.Message
	cur    *protocol.Message
	seq    int
	toolAt map[string]int
}

// NewBuilder creates a builder. stream=false collects history without emitting
// frames (except tool/diff frames are still skipped).
func NewBuilder(source protocol.Source, cid string, stream bool, emit Emitter) *Builder {
	return newBuilderAt(source, cid, stream, emit, 0)
}

// newBuilderAt numbers the messages it produces after seqBase, which is how a
// turn that is appended to a replayed transcript keeps its ids unique.
func newBuilderAt(source protocol.Source, cid string, stream bool, emit Emitter, seqBase int) *Builder {
	return &Builder{
		source: source,
		cid:    cid,
		stream: stream,
		emit:   emit,
		seq:    seqBase,
		toolAt: map[string]int{},
	}
}

func (b *Builder) nextID(role protocol.Role) string {
	b.seq++
	short := b.cid
	if len(short) > 8 {
		short = short[:8]
	}
	return fmt.Sprintf("%s-%d-%s", short, b.seq, role)
}

func (b *Builder) flush() {
	if b.cur == nil {
		return
	}
	if b.cur.Text != "" || b.cur.Thought != "" {
		b.msgs = append(b.msgs, *b.cur)
	}
	b.cur = nil
}

func (b *Builder) appendDelta(role protocol.Role, delta string) *protocol.Message {
	if b.cur == nil || b.cur.Role != role {
		b.flush()
		id := b.nextID(role)
		b.cur = &protocol.Message{ID: id, Role: role, Seq: int64(b.seq)}
	}
	if role == protocol.RoleThought {
		b.cur.Thought += delta
	} else {
		b.cur.Text += delta
	}
	return b.cur
}

// UserText appends a user message chunk.
func (b *Builder) UserText(text string) {
	if text == "" {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.appendDelta(protocol.RoleUser, text)
}

// UserTextWithClientID is UserText for a live turn: the seeded user
// message carries the sending phone's message id (audit A06) so the
// phone merges its optimistic echo by identity, not by text.
func (b *Builder) UserTextWithClientID(text, clientID string) {
	b.UserText(text)
	if clientID == "" {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.cur != nil && b.cur.Role == protocol.RoleUser {
		b.cur.ClientMessageID = clientID
	}
}

// TextDelta appends assistant text and emits a text_delta frame.
func (b *Builder) TextDelta(text string) {
	if text == "" {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	msg := b.appendDelta(protocol.RoleAssistant, text)
	if b.stream && b.emit != nil {
		b.emit(protocol.ServerFrame{
			Type: protocol.ServerTextDelta, Source: b.source, CID: b.cid,
			MessageID: msg.ID, Delta: text,
		})
	}
}

// ThoughtDelta appends thinking text and emits a thought_delta frame.
func (b *Builder) ThoughtDelta(text string) {
	if text == "" {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	msg := b.appendDelta(protocol.RoleThought, text)
	if b.stream && b.emit != nil {
		b.emit(protocol.ServerFrame{
			Type: protocol.ServerThoughtDelta, Source: b.source, CID: b.cid,
			MessageID: msg.ID, Delta: text,
		})
	}
}

// ToolCall records a tool invocation. A repeated id updates the existing entry
// (tool_call_update), matching how ACP reports progress.
func (b *Builder) ToolCall(tc *protocol.ToolCall) {
	if tc == nil || tc.ID == "" {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if idx, ok := b.toolAt[tc.ID]; ok {
		mergeTool(&b.msgs[idx].Tool, tc)
		if b.stream && b.emit != nil {
			b.emit(protocol.ServerFrame{
				Type: protocol.ServerToolCall, Source: b.source, CID: b.cid,
				// Seq travels with the in-place update too: a phone that keys
				// its store by Seq (it must, to merge a reload correctly)
				// otherwise appends a second card for the same tool when it
				// turns green.
				Message: &protocol.Message{
					ID: b.msgs[idx].ID, Role: protocol.RoleTool,
					Tool: b.msgs[idx].Tool, Seq: b.msgs[idx].Seq,
				},
			})
		}
		return
	}
	b.flush()
	msg := protocol.Message{ID: b.nextID(protocol.RoleTool), Role: protocol.RoleTool, Tool: tc, Seq: int64(b.seq)}
	b.msgs = append(b.msgs, msg)
	b.toolAt[tc.ID] = len(b.msgs) - 1
	if b.stream && b.emit != nil {
		b.emit(protocol.ServerFrame{
			Type: protocol.ServerToolCall, Source: b.source, CID: b.cid, Message: &msg,
		})
	}
}

// diffPreviewBytes caps each side of a live diff frame. A whole-file diff
// can be megabytes; pushing it inside one phone-bound frame is how a big
// edit used to blow the socket's per-message limit and drop the phone.
const diffPreviewBytes = 8192

// truncatePreview cuts s at a rune boundary near max bytes, marking the cut.
func truncatePreview(s string, max int) (string, bool) {
	if len(s) <= max {
		return s, false
	}
	cut := max
	for cut > 0 && (s[cut]&0xC0) == 0x80 {
		cut--
	}
	return s[:cut] + "\n…（预览已截断，完整差异见会话历史）", true
}

// Diff records a file change. The stored message keeps the full texts (the
// history the phone reloads); the live frame carries a truncated preview.
func (b *Builder) Diff(d *protocol.Diff) {
	if d == nil || d.Path == "" {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.flush()
	msg := protocol.Message{ID: b.nextID(protocol.RoleAssistant), Role: protocol.RoleAssistant, Diff: d, Seq: int64(b.seq)}
	b.msgs = append(b.msgs, msg)
	if b.stream && b.emit != nil {
		preview := *d
		var cut bool
		preview.OldText, cut = truncatePreview(d.OldText, diffPreviewBytes)
		var cut2 bool
		preview.NewText, cut2 = truncatePreview(d.NewText, diffPreviewBytes)
		preview.Truncated = cut || cut2
		frameMsg := msg
		frameMsg.Diff = &preview
		b.emit(protocol.ServerFrame{
			Type: protocol.ServerDiff, Source: b.source, CID: b.cid, Message: &frameMsg,
		})
	}
}

// Messages flushes and returns everything collected so far.
func (b *Builder) Messages() []protocol.Message {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.flush()
	out := make([]protocol.Message, len(b.msgs))
	copy(out, b.msgs)
	return out
}

// SnapshotMessages returns everything collected so far WITHOUT flushing the
// message still being written: a mid-turn history read must not split the
// streaming message or change the id its later deltas arrive under, or the
// phone loses the first half of the reply. The flushed, ended form is what
// Messages (end of turn) is for; this is the read-only snapshot.
func (b *Builder) SnapshotMessages() []protocol.Message {
	b.mu.Lock()
	defer b.mu.Unlock()
	out := make([]protocol.Message, len(b.msgs))
	copy(out, b.msgs)
	if b.cur != nil && (b.cur.Text != "" || b.cur.Thought != "") {
		out = append(out, *b.cur)
	}
	return out
}

func mergeTool(dst **protocol.ToolCall, update *protocol.ToolCall) {
	if *dst == nil {
		*dst = update
		return
	}
	d := *dst
	if update.Title != "" {
		d.Title = update.Title
	}
	if update.Status != "" {
		d.Status = update.Status
	}
	if update.Kind != "" {
		d.Kind = update.Kind
	}
	if update.Command != "" {
		d.Command = update.Command
	}
	if update.Path != "" {
		d.Path = update.Path
	}
	if update.Output != "" {
		d.Output = update.Output
	}
}

// Apply feeds one decoded session/update into the builder.
func (b *Builder) Apply(u updateEnvelopeFull) {
	switch u.SessionUpdate {
	case "user_message_chunk":
		b.UserText(u.Text)
	case "agent_message_chunk":
		b.TextDelta(u.Text)
	case "agent_thought_chunk":
		b.ThoughtDelta(u.Text)
	case "tool_call", "tool_call_update":
		tc := toolCallFromShape(toolCallShape{
			ToolCallID: u.ToolCallID,
			Title:      u.Title,
			Kind:       u.Kind,
			Status:     u.Status,
			Name:       u.Name,
			Args:       u.Args,
			RawInput:   u.RawInput,
			Content:    u.ToolContent,
		})
		b.ToolCall(tc)
		for _, c := range u.ToolContent {
			if c.Type == "diff" {
				b.Diff(&protocol.Diff{Path: c.Path, OldText: c.OldText, NewText: c.NewText})
			}
		}
	case "plan", "available_commands_update", "current_mode_update",
		"config_option_update", "usage_update", "session_info_update":
		// Not part of the chat timeline; the manager reads what it needs from
		// the same envelope before calling Apply.
	}
}

// toolCallFromShape maps ACP's tool call payload to the phone's compact shape.
func toolCallFromShape(s toolCallShape) *protocol.ToolCall {
	id := s.ToolCallID
	title := firstNonEmpty(s.Title, s.Name, id)
	tc := &protocol.ToolCall{
		ID:     id,
		Title:  title,
		Kind:   s.Kind,
		Status: s.Status,
	}
	tc.Command = argString(s.Args, "Command", "command", "Cmd", "cmd", "commandLine")
	if tc.Command == "" {
		tc.Command = argString(s.RawInput, "Command", "command")
	}
	tc.Path = argString(s.Args, "TargetFile", "targetFile", "Path", "path", "AbsolutePath", "absolutePath", "File", "file")
	if tc.Path == "" {
		tc.Path = argString(s.RawInput, "Path", "path", "TargetFile")
	}
	if tc.Path == "" && len(s.Locations) > 0 {
		tc.Path = s.Locations[0].Path
	}
	// A short summary only: the transcript can hold whole files, and the phone
	// renders tool output as a collapsed card.
	var out strings.Builder
	for _, c := range s.Content {
		if c.Type != "content" || c.Content == nil || c.Content.Type != "text" {
			continue
		}
		if out.Len() > 0 {
			out.WriteString("\n")
		}
		out.WriteString(c.Content.Text)
		if out.Len() > 4096 {
			break
		}
	}
	tc.Output = truncate(out.String(), 4096)
	return tc
}

func truncate(s string, max int) string {
	if len(s) <= max {
		return s
	}
	return s[:max] + "…"
}
