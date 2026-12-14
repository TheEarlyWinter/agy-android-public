package acp

// approval_policy.go mirrors the desktop app's command-execution policy onto
// the phone side.
//
// The desktop reads <genDir>/config/config.json, whose userSettings block
// carries autoExecutionPolicy. When that is EAGER (or the equivalent ALWAYS /
// AUTO), the desktop executes commands without asking. The ACP worker the
// bridge spawns is a separate process and does not inherit that policy, so
// every run_command came back as a permission request on the phone.
//
// This file gives the bridge its own policy layer: it reads the same desktop
// config (read-only, mtime-cached), and lets requestHandler answer ordinary
// permission requests by itself. Questions (ask_question) and a short list of
// destructive / credential-touching commands are never auto-approved.

import (
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"agy-android/shared/protocol"
)

// ApprovalMode is the bridge's -approval-policy value.
type ApprovalMode string

const (
	// ApprovalFollowDesktop (default) mirrors the desktop app's
	// autoExecutionPolicy: auto while it is EAGER, back to asking when the
	// desktop switches to a review/OFF policy.
	ApprovalFollowDesktop ApprovalMode = "follow_desktop"
	// ApprovalAsk always asks the phone, exactly like the bridge did before
	// this feature existed.
	ApprovalAsk ApprovalMode = "ask"
	// ApprovalAuto auto-approves every regular permission request without
	// consulting the desktop config. Questions and the high-risk list still
	// ask.
	ApprovalAuto ApprovalMode = "auto"
)

// ParseApprovalMode validates a -approval-policy value. Empty means the
// default. An unknown value is an error so a typo can never silently widen
// what gets auto-executed.
func ParseApprovalMode(s string) (ApprovalMode, error) {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "", string(ApprovalFollowDesktop):
		return ApprovalFollowDesktop, nil
	case string(ApprovalAsk):
		return ApprovalAsk, nil
	case string(ApprovalAuto):
		return ApprovalAuto, nil
	default:
		return "", &unknownApprovalModeError{s: s}
	}
}

type unknownApprovalModeError struct{ s string }

func (e *unknownApprovalModeError) Error() string {
	return "未知的审批策略 " + e.s + "（可选 follow_desktop / ask / auto）"
}

// desktopConfig is the subset of the desktop config.json the bridge reads.
// autoExecutionPolicy lives under userSettings in the shipped file; the
// top-level field is accepted as a fallback so a schema move does not turn
// auto-execution into silent asking.
type desktopConfig struct {
	AutoExecutionPolicy *string `json:"autoExecutionPolicy"`
	UserSettings        struct {
		AutoExecutionPolicy          *string `json:"autoExecutionPolicy"`
		NonWorkspaceFileAccessPolicy *string `json:"nonWorkspaceFileAccessPolicy"`
	} `json:"userSettings"`
}

// approvalCandidate is one permission request, reduced to what the decision
// needs.
type approvalCandidate struct {
	Question bool
	ToolName string
	Kind     string
	Title    string
	Command  string
	Paths    []string
	Options  []protocol.PermissionOption
}

// approvalDecision is the outcome of evaluating a candidate. Auto means the
// bridge answers the ACP request itself with OptionID and never creates a
// pending card. PolicyAuto records whether the policy alone wanted to approve
// (used only to log requests that were withheld for a safety reason).
type approvalDecision struct {
	Auto       bool
	OptionID   string
	PolicyAuto bool
	Reason     string
}

type approvalPolicy struct {
	mode ApprovalMode
	skip bool // -skip-permissions: agy is launched with --dangerously-skip-permissions
	path string
	log  *log.Logger

	mu       sync.Mutex
	haveStat bool
	lastMod  time.Time
	lastSize int64
	auto     bool   // current desktop-derived decision
	reason   string // why auto is what it is (also the last logged state)

	// statFile / readFile are os.Stat / os.ReadFile in production. They are
	// fields only so a test can interleave a desktop write between the stat
	// and the read.
	statFile func(string) (os.FileInfo, error)
	readFile func(string) ([]byte, error)
}

func newApprovalPolicy(genDir, mode string, skip bool, logger *log.Logger) *approvalPolicy {
	m, err := ParseApprovalMode(mode)
	if err != nil {
		// Options come from code as well as the CLI; never auto-approve on a
		// value we do not understand.
		if logger != nil {
			logger.Printf("[approval-policy] %v，降级为 ask", err)
		}
		m = ApprovalAsk
	}
	p := &approvalPolicy{
		mode: m, skip: skip, log: logger,
		statFile: os.Stat, readFile: os.ReadFile,
	}
	if genDir != "" {
		p.path = filepath.Join(genDir, "config", "config.json")
	}
	return p
}

func (p *approvalPolicy) stat(path string) (os.FileInfo, error) {
	if p.statFile != nil {
		return p.statFile(path)
	}
	return os.Stat(path)
}

func (p *approvalPolicy) read(path string) ([]byte, error) {
	if p.readFile != nil {
		return p.readFile(path)
	}
	return os.ReadFile(path)
}

// Summary is the read-only string the phone shows in /api/v1/meta, e.g.
// "follow_desktop (auto)" or "ask".
func (p *approvalPolicy) Summary() string {
	if p.skip {
		return "auto (skip-permissions)"
	}
	switch p.mode {
	case ApprovalAsk:
		return "ask"
	case ApprovalAuto:
		return "auto"
	default:
		if p.desktopAuto() {
			return "follow_desktop (auto)"
		}
		return "follow_desktop (ask)"
	}
}

// ApprovalPolicySummary reports the live policy for /api/v1/meta. It never
// fails: an unreadable desktop config reports the degraded "ask" state.
func (m *Manager) ApprovalPolicySummary() string {
	if m.approval == nil {
		return "ask"
	}
	return m.approval.Summary()
}

// decide evaluates one permission request.
func (p *approvalPolicy) decide(c approvalCandidate) approvalDecision {
	// ask_question is a choice for the human, never an approval.
	if c.Question {
		return approvalDecision{Reason: "question"}
	}
	if !p.autoEnabled() {
		return approvalDecision{Reason: "ask"}
	}
	if why, hit := highRiskCommand(c); hit {
		return approvalDecision{PolicyAuto: true, Reason: "high-risk: " + why}
	}
	optionID, ok := pickAllowOnce(c.Options)
	if !ok {
		// No allow-once option to select: fall back to asking rather than
		// guessing at an option id.
		return approvalDecision{PolicyAuto: true, Reason: "no-allow-once-option"}
	}
	return approvalDecision{Auto: true, OptionID: optionID, PolicyAuto: true, Reason: "policy"}
}

// autoEnabled reports whether the policy currently wants to auto-approve
// regular permissions at all.
func (p *approvalPolicy) autoEnabled() bool {
	if p.skip {
		return true
	}
	switch p.mode {
	case ApprovalAuto:
		return true
	case ApprovalAsk:
		return false
	default:
		return p.desktopAuto()
	}
}

// desktopAuto reads the desktop config through an mtime cache. Anything that
// keeps us from proving the desktop is in auto mode degrades to asking.
func (p *approvalPolicy) desktopAuto() bool {
	if p.path == "" {
		return p.record(false, "gen-dir 为空，读不到桌面端 config.json，降级为 ask")
	}
	st, err := p.stat(p.path)
	if err != nil {
		return p.record(false, "桌面端 config.json 不可读，降级为 ask: "+err.Error())
	}
	p.mu.Lock()
	fresh := p.haveStat && !st.ModTime().IsZero() &&
		st.ModTime().Equal(p.lastMod) && st.Size() == p.lastSize
	auto := p.auto
	p.mu.Unlock()
	if fresh {
		return auto
	}

	raw, err := p.read(p.path)
	if err != nil {
		// Do not memoize a transient read failure: the next request retries.
		p.mu.Lock()
		p.haveStat = false
		p.mu.Unlock()
		return p.record(false, "桌面端 config.json 不可读，降级为 ask: "+err.Error())
	}
	auto, reason := interpretDesktopConfig(raw)

	// Cache the PRE-read file state: those bytes describe the file at or
	// before that moment. If the desktop wrote in between our stat and our
	// read, the next stat no longer matches, so the next request re-reads and
	// self-heals. (Caching a post-read stat here would pin stale content to
	// the new mtime — EAGER would survive a switch to OFF.)
	p.mu.Lock()
	p.haveStat = true
	p.lastMod = st.ModTime()
	p.lastSize = st.Size()
	p.mu.Unlock()
	return p.record(auto, reason)
}

// record stores a new desktop decision and logs it once per distinct reason,
// so a broken config does not drown the log in one line per tool call.
func (p *approvalPolicy) record(auto bool, reason string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.auto = auto
	if p.reason != reason {
		p.reason = reason
		if p.log != nil {
			p.log.Printf("[approval-policy] %s", reason)
		}
	}
	return auto
}

func interpretDesktopConfig(raw []byte) (bool, string) {
	var cfg desktopConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return false, "桌面端 config.json 解析失败，降级为 ask: " + err.Error()
	}
	value := ""
	if cfg.UserSettings.AutoExecutionPolicy != nil {
		value = *cfg.UserSettings.AutoExecutionPolicy
	} else if cfg.AutoExecutionPolicy != nil {
		value = *cfg.AutoExecutionPolicy
	}
	value = strings.TrimSpace(value)
	if value == "" {
		return false, "桌面端 config.json 未设置 autoExecutionPolicy，降级为 ask"
	}
	if autoExecutionValue(value) {
		return true, "桌面端 autoExecutionPolicy=" + value
	}
	return false, "桌面端 autoExecutionPolicy=" + value + "（询问模式）"
}

// autoExecutionValue maps the desktop enum onto a yes/no. EAGER is what the
// desktop ships; ALWAYS/AUTO are accepted as the equivalent spellings.
func autoExecutionValue(v string) bool {
	n := strings.ToUpper(strings.TrimSpace(v))
	return n == "ALWAYS" || n == "AUTO" ||
		strings.Contains(n, "EAGER") || strings.Contains(n, "ALWAYS")
}

// pickAllowOnce finds the "allow once" option the bridge may answer with.
// allow_always is deliberately not used: a one-shot approval matches what the
// human would have tapped.
func pickAllowOnce(options []protocol.PermissionOption) (string, bool) {
	for _, o := range options {
		if strings.EqualFold(strings.TrimSpace(o.Kind), "allow_once") && o.OptionID != "" {
			return o.OptionID, true
		}
	}
	for _, o := range options {
		if strings.EqualFold(strings.TrimSpace(o.OptionID), "allow_once") {
			return o.OptionID, true
		}
	}
	for _, o := range options {
		joined := strings.ToLower(o.Kind + " " + o.OptionID + " " + o.Name)
		if strings.Contains(joined, "allow") && !strings.Contains(joined, "always") &&
			o.OptionID != "" {
			return o.OptionID, true
		}
	}
	return "", false
}

// ---------------------------------------------------------------------------
// high-risk guard
// ---------------------------------------------------------------------------

type riskPattern struct {
	re  *regexp.Regexp
	why string
}

// destructivePatterns match commands that destroy data or disks outright.
// They keep asking even when the desktop policy is EAGER.
var destructivePatterns = []riskPattern{
	{regexp.MustCompile(`(?i)\bformat(\.com)?\s+["']?[a-z]:`), "格式化磁盘"},
	{regexp.MustCompile(`(?i)\b(format-volume|clear-disk|initialize-disk)\b`), "格式化/初始化磁盘"},
	{regexp.MustCompile(`(?i)\b(diskpart|mkfs(\.[a-z0-9]+)?|sfdisk|wipefs|parted)\b`), "分区工具"},
	{regexp.MustCompile(`(?i)\brm\s+-[a-z]*r[a-z]*f[a-z]*\s+/(\s|\*|$)`), "rm -rf /"},
	{regexp.MustCompile(`(?i)\brm\s+-[a-z]*f[a-z]*r[a-z]*\s+/(\s|\*|$)`), "rm -rf /"},
	{regexp.MustCompile(`(?i)\b(del|erase|rd|rmdir|remove-item)\b[^\n]*[\\/]?c:\\windows\b`), "删除 C:\\Windows"},
	// A destructive verb aimed at a whole user profile: rm -rf /c/Users/...,
	// rd /s /q C:\Users\..., del /q %USERPROFILE%\..., Remove-Item
	// $env:USERPROFILE. Deleting a single project under a profile is still
	// caught — a card is the safe failure here.
	{regexp.MustCompile(`(?i)\b(rm|del|erase|rd|rmdir|remove-item)\b[^\n]*(c:[\\/]+users\b|/c/users\b)`), "删除用户目录（C:\\Users）"},
	{regexp.MustCompile(`(?i)\b(rm|del|erase|rd|rmdir|remove-item)\b[^\n]*(%userprofile%|\$env:userprofile|\$\{env:userprofile\})`), "删除 %USERPROFILE%"},
	// The home directory itself (or its whole contents): rm -rf ~,
	// rm -rf $HOME, rm -rf "${HOME}"/*. A named subdirectory such as
	// ~/.cache is not a match.
	{regexp.MustCompile(`(?i)\b(rm|del|erase|rd|rmdir|remove-item)\b[^\n]*\s["']?(\$home|\$\{home\}|~)/?\*?["']?(\s|$|;|&|\|)`), "删除家目录（~ / $HOME）"},
	{regexp.MustCompile(`(?i)\bbcdedit\b`), "修改启动配置"},
}

// sensitivePathPatterns match the desktop config plus credential/key material.
// Any permission request that names one of these keeps asking, so the bridge
// can never quietly rewrite the very policy file it follows or leak/overwrite
// keys.
var sensitivePathPatterns = []riskPattern{
	{regexp.MustCompile(`(?i)\.gemini[\\/]config`), "桌面端 .gemini\\config"},
	{regexp.MustCompile(`(?i)(^|[\\/])\.ssh[\\/]`), "SSH 密钥目录"},
	{regexp.MustCompile(`(?i)[\\/]\.aws[\\/]`), "AWS 凭据目录"},
	{regexp.MustCompile(`(?i)[\\/]\.gnupg[\\/]`), "GnuPG 密钥目录"},
	{regexp.MustCompile(`(?i)[\\/]\.docker[\\/]config\.json`), "Docker 凭据"},
	{regexp.MustCompile(`(?i)\bid_(rsa|dsa|ecdsa|ed25519)\b`), "SSH 私钥"},
	{regexp.MustCompile(`(?i)\bcredentials(\.json)?\b`), "凭据文件"},
	{regexp.MustCompile(`(?i)\.kdbx\b`), "密码库"},
	{regexp.MustCompile(`(?i)\.pem\b`), "证书/私钥文件"},
}

// highRiskCommand reports whether a permission request must still be shown to
// the phone. The haystack includes the command, the tool title and every path
// the tool reports, because an edit/delete tool names its target in paths
// rather than in a command string.
func highRiskCommand(c approvalCandidate) (string, bool) {
	hay := c.Command + "\n" + c.Title + "\n" + strings.Join(c.Paths, "\n")
	for _, p := range destructivePatterns {
		if p.re.MatchString(hay) {
			return p.why, true
		}
	}
	for _, p := range sensitivePathPatterns {
		if p.re.MatchString(hay) {
			return p.why, true
		}
	}
	return "", false
}

// secretPatterns find credential values ("key = value" pairs, bearer tokens,
// Authorization headers) that must never reach bridge.log.
var secretPatterns = []*regexp.Regexp{
	// An Authorization header masks its whole value (scheme included): masking
	// only the first token would leave a Basic credential sitting in the log.
	regexp.MustCompile(`(?i)\b(authorization\s*:\s*)([^"'\r\n;]+)`),
	regexp.MustCompile(`(?i)\b((?:api[_-]?key|apikey|access[_-]?token|auth[_-]?token|refresh[_-]?token|id[_-]?token|token|client[_-]?secret|secret|password|passwd|pwd)\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s"';]+)`),
	regexp.MustCompile(`(?i)\b(bearer\s+)("[^"]*"|'[^']*'|[^\s"';]+)`),
}

// maskSecrets replaces credential values with *** so a command line can be
// logged for audit without leaking a key.
func maskSecrets(s string) string {
	for _, re := range secretPatterns {
		s = re.ReplaceAllString(s, "${1}***")
	}
	return s
}

// autoApproveDetail is the tail of the [auto-approve] audit line. Masking runs
// before clipping, so a truncated log line can never carry half a credential.
func autoApproveDetail(tool, cmd string) string {
	return "tool=" + tool + " cmd=" + clipCommand(maskSecrets(cmd), 200)
}

// clipCommand flattens a command for one log line.
func clipCommand(s string, max int) string {
	s = strings.TrimSpace(strings.ReplaceAll(strings.ReplaceAll(s, "\r", " "), "\n", " "))
	r := []rune(s)
	if len(r) <= max {
		return s
	}
	return string(r[:max]) + "…"
}
