package acp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"
)

// RPCError is a JSON-RPC 2.0 error object returned by the agent.
type RPCError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
	Data    any    `json:"data,omitempty"`
}

func (e *RPCError) Error() string { return fmt.Sprintf("acp: %d %s", e.Code, e.Message) }

// AuthRequiredCode is the agent's "no credentials" error code.
const AuthRequiredCode = -32000

// ErrAuthRequired is what callers show as "log in once on the PC".
var ErrAuthRequired = errors.New("请先在电脑终端登录一次 agy（在终端执行 agy 完成登录），然后再试")

// ErrAgentGone means the child process died or the pipe closed.
var ErrAgentGone = errors.New("agy acp 进程已退出")

// rpcMessage is one JSON-RPC line in either direction.
type rpcMessage struct {
	JSONRPC string           `json:"jsonrpc"`
	ID      *json.RawMessage `json:"id,omitempty"`
	Method  string           `json:"method,omitempty"`
	Params  json.RawMessage  `json:"params,omitempty"`
	Result  json.RawMessage  `json:"result,omitempty"`
	Error   *RPCError        `json:"error,omitempty"`
}

func (m *rpcMessage) idInt64() (int64, bool) {
	if m.ID == nil {
		return 0, false
	}
	var n int64
	if err := json.Unmarshal(*m.ID, &n); err != nil {
		return 0, false
	}
	return n, true
}

// tailBuffer keeps the last few KB of stderr for diagnostics.
type tailBuffer struct {
	mu  sync.Mutex
	buf []byte
	max int
}

func newTailBuffer(max int) *tailBuffer { return &tailBuffer{max: max} }

func (t *tailBuffer) Write(p []byte) (int, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.buf = append(t.buf, p...)
	if len(t.buf) > t.max {
		t.buf = t.buf[len(t.buf)-t.max:]
	}
	return len(p), nil
}

func (t *tailBuffer) String() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return strings.TrimSpace(string(t.buf))
}

// conn is one `agy acp` process speaking JSON-RPC over stdio.
type conn struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	out    *bufio.Reader
	stderr *tailBuffer
	log    *log.Logger

	writeMu sync.Mutex
	idMu    sync.Mutex
	nextID  int64

	pendMu  sync.Mutex
	pending map[int64]chan *rpcMessage

	deadOnce sync.Once
	dead     chan struct{}

	errMu   sync.Mutex
	exitErr error

	hookMu sync.Mutex
	hooks  map[string]func(json.RawMessage) // sessionId -> session/update handler

	onRequest func(c *conn, id json.RawMessage, method string, params json.RawMessage)

	// notifyLogMu/notifyLogged rate-limit the unknown-notification
	// diagnostic in handleNotification (one line per method per minute).
	notifyLogMu   sync.Mutex
	notifyLogged  map[string]time.Time
}

type connConfig struct {
	Exe       string
	Args      []string
	Env       []string
	Logger    *log.Logger
	OnRequest func(c *conn, id json.RawMessage, method string, params json.RawMessage)
}

func startConn(cfg connConfig) (*conn, error) {
	cmd := exec.Command(cfg.Exe, cfg.Args...)
	cmd.Env = append(os.Environ(), cfg.Env...)
	hideWindow(cmd)

	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	tail := newTailBuffer(8 * 1024)
	cmd.Stderr = tail

	if err := cmd.Start(); err != nil {
		return nil, err
	}
	c := &conn{
		cmd:       cmd,
		stdin:     stdin,
		out:       bufio.NewReaderSize(stdout, 256*1024),
		stderr:    tail,
		log:       cfg.Logger,
		pending:   map[int64]chan *rpcMessage{},
		dead:      make(chan struct{}),
		hooks:     map[string]func(json.RawMessage){},
		onRequest: cfg.OnRequest,
	}
	go c.readLoop()
	go func() {
		err := cmd.Wait()
		c.errMu.Lock()
		c.exitErr = err
		c.errMu.Unlock()
		c.markDead()
	}()
	return c, nil
}

func (c *conn) markDead() {
	c.deadOnce.Do(func() {
		close(c.dead)
		c.pendMu.Lock()
		for id, ch := range c.pending {
			delete(c.pending, id)
			close(ch)
		}
		c.pendMu.Unlock()
	})
}

// ExitError returns why the process died, if it did.
func (c *conn) ExitError() error {
	c.errMu.Lock()
	defer c.errMu.Unlock()
	if c.exitErr != nil {
		return c.exitErr
	}
	return nil
}

// Stderr returns the tail of the child's stderr.
func (c *conn) Stderr() string { return c.stderr.String() }

func (c *conn) alive() bool {
	select {
	case <-c.dead:
		return false
	default:
		return true
	}
}

func (c *conn) readLoop() {
	for {
		line, err := c.out.ReadString('\n')
		if len(line) > 0 {
			trimmed := strings.TrimSpace(line)
			if trimmed != "" {
				c.dispatch([]byte(trimmed))
			}
		}
		if err != nil {
			if err != io.EOF && c.log != nil {
				c.log.Printf("acp: read loop ended: %v (stderr: %s)", err, c.Stderr())
			}
			c.markDead()
			return
		}
	}
}

func (c *conn) dispatch(line []byte) {
	var msg rpcMessage
	if err := json.Unmarshal(line, &msg); err != nil {
		if c.log != nil {
			c.log.Printf("acp: dropping non-JSON stdout line (%d bytes): %.200s", len(line), string(line))
		}
		return
	}
	hasID := msg.ID != nil
	switch {
	case msg.Method != "" && hasID:
		// Agent -> client request. Handled off the reader goroutine so a
		// permission prompt waiting for the phone never blocks the stream.
		if c.log != nil {
			c.log.Printf("acp: agent request %s id=%s", msg.Method, string(*msg.ID))
		}
		if c.onRequest == nil {
			c.respondError(*msg.ID, -32601, "method not supported by bridge")
			return
		}
		go c.onRequest(c, *msg.ID, msg.Method, msg.Params)
	case msg.Method != "":
		c.handleNotification(msg.Method, msg.Params)
	default:
		id, ok := msg.idInt64()
		if !ok {
			return
		}
		c.pendMu.Lock()
		ch := c.pending[id]
		delete(c.pending, id)
		c.pendMu.Unlock()
		if ch != nil {
			ch <- &msg
		}
	}
}

func (c *conn) handleNotification(method string, params json.RawMessage) {
	if method != "session/update" {
		// Never a silent black hole again (v1.4.1 fix 4.3): an agent
		// notification this bridge does not route is exactly how the
		// ask_question hang hid for 21 minutes. Log it, rate-limited to
		// one truncated line per method per minute.
		c.notifyLogMu.Lock()
		if c.notifyLogged == nil {
			c.notifyLogged = map[string]time.Time{}
		}
		last, seen := c.notifyLogged[method]
		if !seen || time.Since(last) > time.Minute {
			c.notifyLogged[method] = time.Now()
			c.notifyLogMu.Unlock()
			if c.log != nil {
				preview := strings.TrimSpace(string(params))
				if len(preview) > 240 {
					preview = preview[:240] + "…"
				}
				c.log.Printf("acp: 未知通知 %s（仅记录，未路由）: %s", method, preview)
			}
			return
		}
		c.notifyLogMu.Unlock()
		return
	}
	var head struct {
		SessionID string `json:"sessionId"`
	}
	if json.Unmarshal(params, &head) != nil {
		return
	}
	c.hookMu.Lock()
	hook := c.hooks[head.SessionID]
	c.hookMu.Unlock()
	if hook != nil {
		hook(params)
	}
}

func (c *conn) setHook(sessionID string, hook func(json.RawMessage)) {
	c.hookMu.Lock()
	if hook == nil {
		delete(c.hooks, sessionID)
	} else {
		c.hooks[sessionID] = hook
	}
	c.hookMu.Unlock()
}

func (c *conn) writeLine(v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	b = append(b, '\n')
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if !c.alive() {
		return ErrAgentGone
	}
	_, err = c.stdin.Write(b)
	return err
}

// notify sends a JSON-RPC notification (no id, no response).
func (c *conn) notify(method string, params any) error {
	return c.writeLine(map[string]any{"jsonrpc": "2.0", "method": method, "params": params})
}

// respond replies to an agent -> client request, echoing its id exactly as it
// arrived. agy numbers session/request_permission with a string, and answering
// a re-encoded integer instead makes the front process drop the answer
// ("dropping client response to unknown request 0") and the turn hangs forever.
func (c *conn) respond(rawID json.RawMessage, result any) {
	_ = c.writeLine(map[string]any{"jsonrpc": "2.0", "id": rawID, "result": result})
}

func (c *conn) respondError(rawID json.RawMessage, code int, message string) {
	_ = c.writeLine(map[string]any{
		"jsonrpc": "2.0",
		"id":      rawID,
		"error":   map[string]any{"code": code, "message": message},
	})
}

// ErrPromptSuppressed means a gated call's admission check refused the
// write (the turn was cancelled first): nothing reached the agent.
var ErrPromptSuppressed = errors.New("prompt 在写出前已被取消")

// call sends a request with an explicit id and waits for the response.
func (c *conn) callID(ctx context.Context, id int64, method string, params any) (json.RawMessage, error) {
	return c.callRegistered(ctx, id, nil, nil, method, params)
}

// callGated is call() with a serialization gate (audit A08 round 2):
// admit is evaluated while holding gate, and the frame is written
// inside the same critical section. A cancel that confirms first
// (same gate) makes admit fail — nothing is written; a prompt that
// wins the gate is fully written before any later cancel can proceed.
func (c *conn) callGated(ctx context.Context, gate sync.Locker, admit func() bool, method string, params any) (json.RawMessage, error) {
	c.idMu.Lock()
	c.nextID++
	id := c.nextID
	c.idMu.Unlock()
	return c.callRegistered(ctx, id, gate, admit, method, params)
}

func (c *conn) callRegistered(ctx context.Context, id int64, gate sync.Locker, admit func() bool, method string, params any) (json.RawMessage, error) {
	if params == nil {
		params = map[string]any{}
	}
	ch := make(chan *rpcMessage, 1)
	c.pendMu.Lock()
	c.pending[id] = ch
	c.pendMu.Unlock()

	req := map[string]any{"jsonrpc": "2.0", "id": id, "method": method, "params": params}
	var writeErr error
	if gate != nil {
		gate.Lock()
		if admit != nil && !admit() {
			gate.Unlock()
			c.pendMu.Lock()
			delete(c.pending, id)
			c.pendMu.Unlock()
			return nil, ErrPromptSuppressed
		}
		writeErr = c.writeLine(req)
		gate.Unlock()
	} else {
		writeErr = c.writeLine(req)
	}
	if writeErr != nil {
		c.pendMu.Lock()
		delete(c.pending, id)
		c.pendMu.Unlock()
		return nil, fmt.Errorf("%w: %v", ErrAgentGone, writeErr)
	}

	select {
	case <-ctx.Done():
		c.pendMu.Lock()
		delete(c.pending, id)
		c.pendMu.Unlock()
		return nil, ctx.Err()
	case msg, ok := <-ch:
		if !ok {
			if ee := c.ExitError(); ee != nil {
				return nil, fmt.Errorf("%w: %v（stderr: %s）", ErrAgentGone, ee, c.Stderr())
			}
			return nil, ErrAgentGone
		}
		if msg.Error != nil {
			if msg.Error.Code == AuthRequiredCode {
				return nil, fmt.Errorf("%w（ACP %d: %s）", ErrAuthRequired, msg.Error.Code, msg.Error.Message)
			}
			return nil, msg.Error
		}
		return msg.Result, nil
	}
}

// call sends a request with the next free id.
func (c *conn) call(ctx context.Context, method string, params any) (json.RawMessage, error) {
	c.idMu.Lock()
	c.nextID++
	id := c.nextID
	c.idMu.Unlock()
	return c.callID(ctx, id, method, params)
}

// initialize performs the minimal handshake: no clientInfo, protocolVersion 1,
// id must be 1 (the plan pins it), then the `initialized` notification.
//
// It also declares the elicitation form capability (v1.4.1, Gate 0 measured
// on agy 1.5.29): without it the front process never sends
// elicitation/create for ask_question — the tool goes "pending", the turn
// hangs, and no answerable request ever reaches the bridge.
func (c *conn) initialize(ctx context.Context) (initializeResult, error) {
	var res initializeResult
	raw, err := c.callID(ctx, 1, "initialize", map[string]any{
		"protocolVersion": 1,
		"clientCapabilities": map[string]any{
			"elicitation": map[string]any{"form": map[string]any{}},
		},
	})
	if err != nil {
		return res, err
	}
	if err := json.Unmarshal(raw, &res); err != nil {
		return res, fmt.Errorf("initialize 返回无法解析: %w", err)
	}
	if err := c.notify("initialized", map[string]any{}); err != nil {
		return res, err
	}
	return res, nil
}

func (c *conn) close() {
	if !c.alive() {
		return
	}
	_ = c.stdin.Close()
	select {
	case <-c.dead:
	case <-time.After(2 * time.Second):
	}
	if c.cmd.Process != nil {
		_ = c.cmd.Process.Kill()
	}
	c.markDead()
}
