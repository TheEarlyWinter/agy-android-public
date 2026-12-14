package acp

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

func writeDesktopConfigAt(t *testing.T, genDir, policy string, when time.Time) string {
	t.Helper()
	path := filepath.Join(genDir, "config", "config.json")
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatalf("mkdir config: %v", err)
	}
	body, err := json.Marshal(map[string]any{
		"userSettings": map[string]any{"autoExecutionPolicy": policy},
	})
	if err != nil {
		t.Fatalf("marshal config: %v", err)
	}
	if err := os.WriteFile(path, body, 0o644); err != nil {
		t.Fatalf("write config: %v", err)
	}
	if !when.IsZero() {
		if err := os.Chtimes(path, when, when); err != nil {
			t.Fatalf("chtimes: %v", err)
		}
	}
	return path
}

func writeDesktopConfig(t *testing.T, genDir, policy string) string {
	t.Helper()
	return writeDesktopConfigAt(t, genDir, policy, time.Time{})
}

// newApprovalManager builds a fake-agent manager with a specific approval
// policy. Logs go to io.Discard so policy lines do not pollute test output.
func newApprovalManager(t *testing.T, rec *recorder, genDir, policy string, extraEnv ...string) *Manager {
	t.Helper()
	env := append([]string{"ACP_FAKE_HELPER=1"}, extraEnv...)
	m := NewManager(Options{
		Exe:            os.Args[0],
		GenDir:         genDir,
		StateDir:       t.TempDir(),
		IdleTimeout:    time.Minute,
		Logger:         log.New(io.Discard, "", 0),
		Env:            env,
		ApprovalPolicy: policy,
	})
	m.SetSink(rec.emit)
	t.Cleanup(m.Close)
	return m
}

type promptOutcome struct {
	stop string
	err  error
}

func startPrompt(t *testing.T, m *Manager, ctx context.Context) <-chan promptOutcome {
	t.Helper()
	out := make(chan promptOutcome, 1)
	go func() {
		stop, err := m.Prompt(ctx, protocol.SourceDesktop, fakeCID, "你好", nil)
		out <- promptOutcome{stop: stop, err: err}
	}()
	return out
}

// waitPromptDone drains frames until the prompt finishes. When failOnPermission
// is set, a permission card is an immediate failure (the whole point of the
// auto-approve tests).
func waitPromptDone(t *testing.T, rec *recorder, done <-chan promptOutcome, failOnPermission bool) {
	t.Helper()
	deadline := time.After(25 * time.Second)
	for {
		select {
		case res := <-done:
			if res.err != nil {
				t.Fatalf("Prompt: %v", res.err)
			}
			if res.stop != "end_turn" {
				t.Fatalf("stop = %q", res.stop)
			}
			return
		case f := <-rec.ch:
			if failOnPermission && f.Type == protocol.ServerPermissionRequest {
				t.Fatalf("permission card leaked while auto-approving: %+v", f.Permission)
			}
		case <-deadline:
			t.Fatalf("prompt did not finish; frames=%v", frameTypes(rec.snapshot()))
		}
	}
}

func countFrames(rec *recorder, typ string) int {
	n := 0
	for _, f := range rec.snapshot() {
		if f.Type == typ {
			n++
		}
	}
	return n
}

// ---------------------------------------------------------------------------
// mode parsing / summary
// ---------------------------------------------------------------------------

func TestParseApprovalMode(t *testing.T) {
	ok := []struct{ in string; want ApprovalMode }{
		{"", ApprovalFollowDesktop},
		{"follow_desktop", ApprovalFollowDesktop},
		{"ASK", ApprovalAsk},
		{" auto ", ApprovalAuto},
	}
	for _, c := range ok {
		got, err := ParseApprovalMode(c.in)
		if err != nil || got != c.want {
			t.Fatalf("ParseApprovalMode(%q) = %q, %v; want %q", c.in, got, err, c.want)
		}
	}
	if _, err := ParseApprovalMode("yolo"); err == nil {
		t.Fatal("unknown mode must be rejected")
	}
}

func TestApprovalPolicySummary(t *testing.T) {
	gen := t.TempDir()
	writeDesktopConfig(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
	if got := newApprovalPolicy(gen, "", false, nil).Summary(); got != "follow_desktop (auto)" {
		t.Fatalf("summary = %q", got)
	}
	writeDesktopConfigAt(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_OFF", time.Now().Add(2*time.Second))
	if got := newApprovalPolicy(gen, "", false, nil).Summary(); got != "follow_desktop (ask)" {
		t.Fatalf("summary = %q", got)
	}
	if got := newApprovalPolicy("", "ask", false, nil).Summary(); got != "ask" {
		t.Fatalf("summary = %q", got)
	}
	if got := newApprovalPolicy("", "auto", false, nil).Summary(); got != "auto" {
		t.Fatalf("summary = %q", got)
	}
	if got := newApprovalPolicy("", "auto", true, nil).Summary(); got != "auto (skip-permissions)" {
		t.Fatalf("summary = %q", got)
	}
}

// ---------------------------------------------------------------------------
// desktop config reading
// ---------------------------------------------------------------------------

func TestInterpretDesktopConfig(t *testing.T) {
	cases := []struct {
		name   string
		raw    string
		auto   bool
		reason string
	}{
		{"eager under userSettings", `{"userSettings":{"autoExecutionPolicy":"CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"}}`, true, "EAGER"},
		{"always", `{"userSettings":{"autoExecutionPolicy":"ALWAYS"}}`, true, "ALWAYS"},
		{"auto", `{"userSettings":{"autoExecutionPolicy":"AUTO"}}`, true, "AUTO"},
		{"top-level fallback", `{"autoExecutionPolicy":"CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"}`, true, "EAGER"},
		{"off", `{"userSettings":{"autoExecutionPolicy":"CASCADE_COMMANDS_AUTO_EXECUTION_OFF"}}`, false, "询问模式"},
		{"request review", `{"userSettings":{"autoExecutionPolicy":"CASCADE_COMMANDS_REQUEST_REVIEW"}}`, false, "询问模式"},
		{"missing key", `{"userSettings":{}}`, false, "未设置 autoExecutionPolicy"},
		{"corrupt json", `{"userSettings":`, false, "解析失败"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			auto, reason := interpretDesktopConfig([]byte(c.raw))
			if auto != c.auto || !strings.Contains(reason, c.reason) {
				t.Fatalf("got auto=%v reason=%q; want auto=%v reason~%q", auto, reason, c.auto, c.reason)
			}
		})
	}
}

func TestApprovalPolicyDegradesToAsk(t *testing.T) {
	t.Run("missing dir", func(t *testing.T) {
		p := newApprovalPolicy(filepath.Join(t.TempDir(), "nope"), "", false, nil)
		if p.autoEnabled() {
			t.Fatal("missing config must degrade to ask")
		}
		if !strings.Contains(p.reason, "不可读") || !strings.Contains(p.reason, "降级") {
			t.Fatalf("reason = %q", p.reason)
		}
	})
	t.Run("corrupt file", func(t *testing.T) {
		gen := t.TempDir()
		path := filepath.Join(gen, "config")
		if err := os.MkdirAll(path, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(path, "config.json"), []byte("{not json"), 0o644); err != nil {
			t.Fatal(err)
		}
		p := newApprovalPolicy(gen, "", false, nil)
		if p.autoEnabled() {
			t.Fatal("corrupt config must degrade to ask")
		}
		if !strings.Contains(p.reason, "解析失败") {
			t.Fatalf("reason = %q", p.reason)
		}
	})
	t.Run("empty gen dir", func(t *testing.T) {
		p := newApprovalPolicy("", "follow_desktop", false, nil)
		if p.autoEnabled() {
			t.Fatal("empty gen-dir must degrade to ask")
		}
	})
}

func TestApprovalPolicyHotReload(t *testing.T) {
	gen := t.TempDir()
	base := time.Now().Add(-time.Minute)
	writeDesktopConfigAt(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER", base)
	p := newApprovalPolicy(gen, "", false, nil)
	if !p.autoEnabled() {
		t.Fatal("EAGER should auto-approve")
	}
	// Cache hit path must not re-read: a same-mtime/size edit stays invisible
	// (that is the whole point of the mtime cache).
	writeDesktopConfigAt(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER", base)
	if !p.autoEnabled() {
		t.Fatal("unchanged config should still auto-approve")
	}
	// Desktop switches to review: next request must go back to asking.
	writeDesktopConfigAt(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_OFF", base.Add(time.Second))
	if p.autoEnabled() {
		t.Fatal("switch to OFF must stop auto-approval")
	}
	// And back on.
	writeDesktopConfigAt(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER", base.Add(2*time.Second))
	if !p.autoEnabled() {
		t.Fatal("switch back to EAGER must resume auto-approval")
	}
}

// TestApprovalPolicyRereadsWhenFileChangesDuringRead covers the window
// between the stat and the read: the bytes we parsed are the old ones, but the
// file on disk already has a new mtime. The cache must be keyed by the
// pre-read stat, so the next request re-reads (EAGER cannot outlive a switch
// to a review policy).
func TestApprovalPolicyRereadsWhenFileChangesDuringRead(t *testing.T) {
	gen := t.TempDir()
	// ALWAYS and OFFREQ are the same byte length, so only the mtime can
	// invalidate the cache.
	path := writeDesktopConfigAt(t, gen, "ALWAYS", time.Now().Add(-time.Minute))
	p := newApprovalPolicy(gen, "", false, nil)

	first := true
	p.readFile = func(name string) ([]byte, error) {
		old, err := os.ReadFile(name)
		if err != nil {
			return nil, err
		}
		if first {
			first = false
			// The desktop flips to a review policy after our stat, before the
			// bytes are consumed.
			body := []byte(`{"userSettings":{"autoExecutionPolicy":"OFFREQ"}}`)
			if err := os.WriteFile(path, body, 0o644); err != nil {
				t.Fatalf("rewrite config: %v", err)
			}
		}
		return old, nil
	}

	if !p.autoEnabled() {
		t.Fatal("first read should see ALWAYS")
	}
	if p.autoEnabled() {
		t.Fatal("stale auto decision survived a mid-read switch to a review policy")
	}
}

// ---------------------------------------------------------------------------
// decision rules
// ---------------------------------------------------------------------------

func allowOptions() []protocol.PermissionOption {
	return []protocol.PermissionOption{
		{OptionID: "allow_once", Name: "允许一次", Kind: "allow_once"},
		{OptionID: "allow_always", Name: "总是允许", Kind: "allow_always"},
		{OptionID: "reject_once", Name: "拒绝", Kind: "reject_once"},
	}
}

func TestApprovalDecision(t *testing.T) {
	gen := t.TempDir()
	writeDesktopConfig(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
	eager := newApprovalPolicy(gen, "", false, nil)
	ask := newApprovalPolicy("", "ask", false, nil)
	auto := newApprovalPolicy("", "auto", false, nil)

	base := approvalCandidate{ToolName: "run_command", Kind: "execute", Title: "Run command", Command: "dir", Options: allowOptions()}

	if d := eager.decide(base); !d.Auto || d.OptionID != "allow_once" {
		t.Fatalf("eager regular command: %+v", d)
	}
	if d := auto.decide(base); !d.Auto {
		t.Fatalf("auto mode: %+v", d)
	}
	if d := ask.decide(base); d.Auto || d.PolicyAuto {
		t.Fatalf("ask mode must never auto-approve: %+v", d)
	}

	q := base
	q.Question = true
	if d := eager.decide(q); d.Auto || d.PolicyAuto {
		t.Fatalf("question must never auto-approve: %+v", d)
	}
	if d := auto.decide(q); d.Auto {
		t.Fatalf("auto mode must still ask questions: %+v", d)
	}

	danger := base
	danger.Command = "rm -rf /"
	if d := eager.decide(danger); d.Auto || !d.PolicyAuto || !strings.Contains(d.Reason, "high-risk") {
		t.Fatalf("high-risk must stay on the phone even under EAGER: %+v", d)
	}
	if d := auto.decide(danger); d.Auto {
		t.Fatalf("auto mode must still gate high-risk commands: %+v", d)
	}

	noOnce := base
	noOnce.Options = []protocol.PermissionOption{
		{OptionID: "allow_always", Name: "总是允许", Kind: "allow_always"},
	}
	if d := eager.decide(noOnce); d.Auto || d.Reason != "no-allow-once-option" {
		t.Fatalf("missing allow_once must fall back to asking: %+v", d)
	}
}

func TestPickAllowOnce(t *testing.T) {
	cases := []struct {
		name string
		in   []protocol.PermissionOption
		id   string
		ok   bool
	}{
		{"kind allow_once", allowOptions(), "allow_once", true},
		{"option id only", []protocol.PermissionOption{{OptionID: "allow_once"}}, "allow_once", true},
		{"name fallback", []protocol.PermissionOption{{OptionID: "a1", Name: "Allow this command"}}, "a1", true},
		{"always is not once", []protocol.PermissionOption{{OptionID: "allow_always", Kind: "allow_always"}}, "", false},
		{"empty", nil, "", false},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			id, ok := pickAllowOnce(c.in)
			if id != c.id || ok != c.ok {
				t.Fatalf("got %q,%v want %q,%v", id, ok, c.id, c.ok)
			}
		})
	}
}

func TestHighRiskCommand(t *testing.T) {
	cases := []struct {
		name string
		c    approvalCandidate
		hit  bool
	}{
		{"rm -rf /", approvalCandidate{Command: "rm -rf /"}, true},
		{"rm -fr /", approvalCandidate{Command: "sudo rm -fr /*"}, true},
		{"rm -rf tmp", approvalCandidate{Command: "rm -rf /tmp/build"}, false},
		{"format drive", approvalCandidate{Command: `format C: /q`}, true},
		{"npm run format", approvalCandidate{Command: "npm run format"}, false},
		{"diskpart", approvalCandidate{Command: "diskpart"}, true},
		{"mkfs", approvalCandidate{Command: "mkfs.ext4 /dev/sdb1"}, true},
		{"delete windows", approvalCandidate{Command: `del /f /s /q C:\Windows\System32`}, true},
		{"git bash user dir", approvalCandidate{Command: "rm -rf /c/Users/xxx"}, true},
		{"windows user dir", approvalCandidate{Command: `rm -rf C:\Users\xxx`}, true},
		{"forward slash user dir", approvalCandidate{Command: "rm -rf c:/Users/xxx"}, true},
		{"rd user dir", approvalCandidate{Command: `rd /s /q C:\Users\xxx`}, true},
		{"del userprofile", approvalCandidate{Command: `del /q %USERPROFILE%\Documents`}, true},
		{"remove-item env userprofile", approvalCandidate{Command: `Remove-Item -Recurse -Force $env:USERPROFILE`}, true},
		{"rm home", approvalCandidate{Command: "rm -rf ~"}, true},
		{"rm dollar home", approvalCandidate{Command: "rm -rf $HOME"}, true},
		{"rm braced home", approvalCandidate{Command: `rm -rf "${HOME}"`}, true},
		{"rm home contents", approvalCandidate{Command: "rm -rf ~/*"}, true},
		{"rm home subdir is fine", approvalCandidate{Command: "rm -rf ~/.cache"}, false},
		{"listing home is fine", approvalCandidate{Command: "ls ~"}, false},
		{"lookalike user dir", approvalCandidate{Command: "rm -rf /c/UsersBackup/x"}, false},
		{"gemini config", approvalCandidate{Command: `Set-Content C:\Users\x\.gemini\config\config.json -Value 1`}, true},
		{"gemini config via path", approvalCandidate{ToolName: "edit_file", Paths: []string{`C:\Users\x\.gemini\config\config.json`}}, true},
		{"ssh key", approvalCandidate{Command: "rm -f ~/.ssh/id_rsa"}, true},
		{"id_ed25519", approvalCandidate{Command: "cat id_ed25519 > x"}, true},
		{"credentials", approvalCandidate{Paths: []string{`C:\Users\x\.aws\credentials`}}, true},
		{"plain test", approvalCandidate{Command: "go test ./..."}, false},
		{"git status", approvalCandidate{Command: "git status"}, false},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if _, hit := highRiskCommand(c.c); hit != c.hit {
				t.Fatalf("highRiskCommand(%+v) = %v, want %v", c.c, hit, c.hit)
			}
		})
	}
}

func TestMaskSecrets(t *testing.T) {
	cases := []struct{ name, in, want, leak string }{
		{"env api key", `export API_KEY=abc123 && dir`, `API_KEY=***`, "abc123"},
		{"bearer header", `curl -H "Authorization: Bearer sk-live-123" https://x`, "Authorization: ***", "sk-live-123"},
		{"basic header", `curl -H "Authorization: Basic dXNlcjpwYXNz" https://x`, "Authorization: ***", "dXNlcjpwYXNz"},
		{"bare bearer", `echo Bearer sk-live-123`, "Bearer ***", "sk-live-123"},
		{"long form password", "mysql --password=hunter2 -e 'select 1'", "--password=***", "hunter2"},
		{"client secret pair", `curl --data "client_secret=s3cr3t" https://x`, "client_secret=***", "s3cr3t"},
		{"plain command untouched", "go test ./...", "go test ./...", ""},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			got := maskSecrets(c.in)
			if !strings.Contains(got, c.want) {
				t.Fatalf("maskSecrets(%q) = %q, want it to contain %q", c.in, got, c.want)
			}
			if c.leak != "" && strings.Contains(got, c.leak) {
				t.Fatalf("maskSecrets(%q) leaked %q: %q", c.in, c.leak, got)
			}
		})
	}
}

func TestAutoApproveDetailMasksBeforeClipping(t *testing.T) {
	// The value starts right at the 200-rune clip point. Clipping first would
	// leave a raw prefix of the key in the log; masking first turns it into
	// ***, which fits.
	cmd := strings.Repeat("x", 185) + " --api-key=" + strings.Repeat("S", 60)
	got := autoApproveDetail("run_command", cmd)
	if strings.Contains(got, "S") {
		t.Fatalf("raw secret prefix survived clipping: %q", got)
	}
	if !strings.Contains(got, "api-key=***") {
		t.Fatalf("masked value missing: %q", got)
	}
	if !strings.Contains(got, "tool=run_command") {
		t.Fatalf("detail lost the tool: %q", got)
	}
}

// ---------------------------------------------------------------------------
// end-to-end through the fake ACP agent
// ---------------------------------------------------------------------------

func TestFollowDesktopEagerAutoApprovesWithoutCard(t *testing.T) {
	gen := t.TempDir()
	writeDesktopConfig(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
	rec := newRecorder()
	permOut := filepath.Join(t.TempDir(), "perm.txt")
	m := newApprovalManager(t, rec, gen, "", "ACP_FAKE_PERM_OUT="+permOut)

	if got := m.ApprovalPolicySummary(); got != "follow_desktop (auto)" {
		t.Fatalf("summary = %q", got)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	waitPromptDone(t, rec, startPrompt(t, m, ctx), true)

	if n := countFrames(rec, protocol.ServerPermissionRequest); n != 0 {
		t.Fatalf("permission frames = %d, want 0", n)
	}
	if perms, _ := m.Pending(protocol.SourceDesktop, fakeCID); len(perms) != 0 {
		t.Fatalf("pending = %d, want 0", len(perms))
	}
	b, err := os.ReadFile(permOut)
	if err != nil {
		t.Fatalf("agent never received an answer: %v", err)
	}
	if string(b) != "selected:allow_once" {
		t.Fatalf("agent got %q", b)
	}
}

func TestFollowDesktopOffStillPopsUp(t *testing.T) {
	gen := t.TempDir()
	writeDesktopConfig(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_OFF")
	rec := newRecorder()
	m := newApprovalManager(t, rec, gen, "")

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	done := startPrompt(t, m, ctx)

	perm := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if perm.Permission == nil || perm.Permission.ToolName != "run_command" {
		t.Fatalf("permission payload: %+v", perm.Permission)
	}
	if perms, _ := m.Pending(protocol.SourceDesktop, fakeCID); len(perms) != 1 {
		t.Fatalf("pending = %d, want 1", len(perms))
	}
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission: %v", err)
	}
	waitPromptDone(t, rec, done, false)
}

func TestAskModeIgnoresDesktopEager(t *testing.T) {
	gen := t.TempDir()
	writeDesktopConfig(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
	rec := newRecorder()
	m := newApprovalManager(t, rec, gen, "ask")
	if got := m.ApprovalPolicySummary(); got != "ask" {
		t.Fatalf("summary = %q", got)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	done := startPrompt(t, m, ctx)

	perm := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission: %v", err)
	}
	waitPromptDone(t, rec, done, false)
}

func TestAutoModeWithoutDesktopConfig(t *testing.T) {
	rec := newRecorder()
	permOut := filepath.Join(t.TempDir(), "perm.txt")
	m := newApprovalManager(t, rec, t.TempDir(), "auto", "ACP_FAKE_PERM_OUT="+permOut)

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	waitPromptDone(t, rec, startPrompt(t, m, ctx), true)

	b, err := os.ReadFile(permOut)
	if err != nil || string(b) != "selected:allow_once" {
		t.Fatalf("agent got %q, err=%v", string(b), err)
	}
}

func TestQuestionNeverAutoApproved(t *testing.T) {
	rec := newRecorder()
	m := newApprovalManager(t, rec, t.TempDir(), "auto", "ACP_FAKE_MODE=question")

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	done := startPrompt(t, m, ctx)

	q := rec.waitFor(t, protocol.ServerQuestion, 15*time.Second)
	if q.Question == nil || q.Question.ID == "" {
		t.Fatalf("question payload: %+v", q.Question)
	}
	if perms, qs := m.Pending(protocol.SourceDesktop, fakeCID); len(perms) != 0 || len(qs) != 1 {
		t.Fatalf("pending perms=%d questions=%d", len(perms), len(qs))
	}
	if err := m.ResolveQuestion(protocol.SourceDesktop, fakeCID, q.Question.ID, []string{"allow_once"}, nil); err != nil {
		t.Fatalf("ResolveQuestion: %v", err)
	}
	waitPromptDone(t, rec, done, false)
}

func TestHighRiskStaysOnPhoneEvenUnderEager(t *testing.T) {
	gen := t.TempDir()
	writeDesktopConfig(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
	rec := newRecorder()
	m := newApprovalManager(t, rec, gen, "", "ACP_FAKE_MODE=danger")

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	done := startPrompt(t, m, ctx)

	perm := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if perm.Permission == nil || !strings.Contains(perm.Permission.Command, "rm -rf /") {
		t.Fatalf("permission payload: %+v", perm.Permission)
	}
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission: %v", err)
	}
	waitPromptDone(t, rec, done, false)
}

// TestAutoApproveLogMasksSecrets drives the whole path: fake agent, policy
// auto-approval, and the audit line in bridge.log.
func TestAutoApproveLogMasksSecrets(t *testing.T) {
	gen := t.TempDir()
	writeDesktopConfig(t, gen, "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
	rec := newRecorder()
	var logs bytes.Buffer
	m := NewManager(Options{
		Exe:            os.Args[0],
		GenDir:         gen,
		StateDir:       t.TempDir(),
		IdleTimeout:    time.Minute,
		Logger:         log.New(&logs, "", 0),
		Env:            []string{"ACP_FAKE_HELPER=1", "ACP_FAKE_MODE=secret"},
		ApprovalPolicy: "auto",
	})
	m.SetSink(rec.emit)
	t.Cleanup(m.Close)

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	waitPromptDone(t, rec, startPrompt(t, m, ctx), true)

	out := logs.String()
	if !strings.Contains(out, "[auto-approve]") {
		t.Fatalf("audit line missing: %s", out)
	}
	if strings.Contains(out, "abc123") || strings.Contains(out, "sk-live-zzz") {
		t.Fatalf("credential leaked into the log: %s", out)
	}
	if !strings.Contains(out, "API_KEY=***") || !strings.Contains(out, "Bearer ***") {
		t.Fatalf("audit line is not masked: %s", out)
	}
}

func TestCorruptDesktopConfigStillPopsUp(t *testing.T) {
	gen := t.TempDir()
	path := filepath.Join(gen, "config")
	if err := os.MkdirAll(path, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(path, "config.json"), []byte("{oops"), 0o644); err != nil {
		t.Fatal(err)
	}
	rec := newRecorder()
	m := newApprovalManager(t, rec, gen, "")
	if got := m.ApprovalPolicySummary(); got != "follow_desktop (ask)" {
		t.Fatalf("summary = %q", got)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	done := startPrompt(t, m, ctx)

	perm := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission: %v", err)
	}
	waitPromptDone(t, rec, done, false)
}
