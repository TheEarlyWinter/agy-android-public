// `agy-bridge doctor`: one screen of read-only checks over every high-traffic
// deployment surface (listening port, state dir, agy CLI handshake, brain
// dirs, daemon scripts, public endpoint).
//
// Hard rules this file keeps:
//   - read-only: no daemon is started or stopped, no state file is written,
//     no database is opened, no credential file is read or even looked for;
//   - the only file this command ever creates is a temp file used to prove the
//     state dir is writable, removed immediately after;
//   - nothing secret reaches the output: paired devices are reported as a
//     count, never as ids or hashes.
//
// Exit code: 0 when no check failed, 1 when at least one did.
package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/bridge/internal/auth"
	"agy-android/bridge/internal/server"
	"agy-android/shared/protocol"
)

// The four states a single check can end in.
const (
	statusPass = "pass"
	statusWarn = "warn"
	statusFail = "fail"
	statusSkip = "skip"
)

// doctorCheckTimeouts keeps every probe short: a doctor run is something the
// user waits for with the phone in hand.
const (
	doctorHealthTimeout  = 2 * time.Second
	doctorACPRunTimeout  = 8 * time.Second
	doctorPublicTimeout  = 5 * time.Second
	doctorScriptRelative = "deploy/windows-daemon/agy-daemon.ps1"
)

// checkResult is one line of the report, and one element of the -json output.
type checkResult struct {
	Status string `json:"status"` // pass | warn | fail | skip
	Name   string `json:"name"`
	Detail string `json:"detail"`
	Hint   string `json:"hint"`
}

// doctorReport is the whole -json payload.
type doctorReport struct {
	Checks  []checkResult `json:"checks"`
	OK      bool          `json:"ok"`
	Version string        `json:"version"`
}

// failed reports whether any check failed (which drives the exit code).
func (r doctorReport) failed() bool {
	for _, c := range r.Checks {
		if c.Status == statusFail {
			return true
		}
	}
	return false
}

// ---------------------------------------------------------------------------
// command
// ---------------------------------------------------------------------------

func doctorCmd(args []string) {
	os.Exit(runDoctor(args, os.Stdout))
}

// runDoctor parses the flags, runs every check and writes the report. It
// returns the process exit code so tests can drive it without os.Exit.
func runDoctor(args []string, stdout io.Writer) int {
	fs, common := newFlags("doctor")
	addr := fs.String("addr", server.DefaultAddr, "宿主监听地址（只探测这一个端口）")
	genDir := fs.String("gen-dir", defaultGenDir(), "Antigravity 数据根目录（默认 %USERPROFILE%\\.gemini）")
	exe := fs.String("exe", defaultExe(), "agy 可执行文件")
	publicURL := fs.String("public-url", "", "手机实际要连的公网地址，如 https://1.2.3.4:30443；不传就跳过公网检查")
	fp := fs.String("fp", "", "自签证书的叶子证书 SHA-256 指纹（sha256:<hex>），传了就和公网证书逐字符比对")
	asJSON := fs.Bool("json", false, "输出机器可读的 JSON")
	_ = fs.Parse(args)

	d := &doctor{
		addr:      *addr,
		stateDir:  common.state,
		genDir:    *genDir,
		exe:       *exe,
		publicURL: *publicURL,
		fp:        *fp,
		ctx:       context.Background(),
		probeACP:  probeACP,
	}
	report := d.run()
	if *asJSON {
		writeDoctorJSON(stdout, report)
	} else {
		renderDoctorText(stdout, report)
	}
	if report.failed() {
		return 1
	}
	return 0
}

// ---------------------------------------------------------------------------
// doctor
// ---------------------------------------------------------------------------

// acpProbeFunc performs the read-only ACP handshake. It is a field on doctor
// so the tests can swap the subprocess for a preset answer.
type acpProbeFunc func(ctx context.Context, exe string) (acpProbe, error)

type doctor struct {
	addr      string
	stateDir  string
	genDir    string
	exe       string
	publicURL string
	fp        string

	ctx context.Context

	// probeACP defaults to a handshake over the daemon's own argv.
	probeACP acpProbeFunc
	// daemonScript, when set, is inspected instead of searching upwards from
	// the working directory / executable (tests).
	daemonScript string
}

// run executes the six checks in the order the report shows them.
func (d *doctor) run() doctorReport {
	if d.ctx == nil {
		d.ctx = context.Background()
	}
	if d.probeACP == nil {
		d.probeACP = probeACP
	}
	checks := []checkResult{
		d.checkBridgePort(),
		d.checkStateDir(),
		d.checkAGYCLI(),
		d.checkBrainDirs(),
		d.checkDaemonScripts(),
		d.checkPublicEndpoint(),
	}
	rep := doctorReport{Checks: checks, Version: version, OK: true}
	rep.OK = !rep.failed()
	return rep
}

// ---------------------------------------------------------------------------
// 1. bridge_port
// ---------------------------------------------------------------------------

// checkBridgePort asks the one address it was given whether an agy-bridge is
// answering. It never walks a port range: the neighbouring port belongs to
// other software and is not ours to probe.
func (d *doctor) checkBridgePort() checkResult {
	const name = "bridge_port"
	base := d.addr
	if !strings.Contains(base, "://") {
		base = "http://" + base
	}
	client := &http.Client{Timeout: doctorHealthTimeout}
	resp, err := client.Get(strings.TrimRight(base, "/") + "/api/v1/health")
	if err != nil {
		return checkResult{
			Status: statusWarn,
			Name:   name,
			Detail: fmt.Sprintf("%s 上没有服务在监听（%v）", d.addr, err),
			Hint:   "手机连不上之前先在电脑上运行 agy-bridge serve",
		}
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if resp.StatusCode == http.StatusOK && healthOK(body) {
		return checkResult{
			Status: statusPass,
			Name:   name,
			Detail: fmt.Sprintf("%s 上的 agy-bridge 健康响应正常", d.addr),
		}
	}
	return checkResult{
		Status: statusFail,
		Name:   name,
		Detail: fmt.Sprintf("%s 被别的进程占用了：HTTP %d，响应不是 agy-bridge 的 {\"ok\":true}", d.addr, resp.StatusCode),
		Hint:   "先停掉占用这个端口的程序，或把 agy-bridge 换到别的端口（serve/pair 的 -addr 与 -public-url 要一致）",
	}
}

// healthOK reports whether body is the daemon's health payload.
func healthOK(body []byte) bool {
	var v struct {
		OK bool `json:"ok"`
	}
	if err := json.Unmarshal(bytes.TrimSpace(body), &v); err != nil {
		return false
	}
	return v.OK
}

// ---------------------------------------------------------------------------
// 2. state_dir
// ---------------------------------------------------------------------------

// checkStateDir looks at the state directory without creating it: whether it
// exists, is readable, is writable (proved with a temp file that is removed at
// once), how many devices are paired (count only) and how fresh the logs are.
func (d *doctor) checkStateDir() checkResult {
	const name = "state_dir"
	dir := d.stateDir
	st, err := os.Stat(dir)
	if errors.Is(err, os.ErrNotExist) {
		// Not a fault yet: serve/pair create the directory, so a fresh
		// machine legitimately has none.
		return checkResult{
			Status: statusWarn,
			Name:   name,
			Detail: fmt.Sprintf("%s 还不存在（守护服务还没在这台电脑上跑过）", dir),
			Hint:   "运行一次 agy-bridge pair（或 serve）就会建好状态目录",
		}
	}
	if err != nil {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("状态目录 %s 打不开（%v）", dir, err),
			Hint:   "检查路径拼写和目录权限，或用 -state 指定别的位置",
		}
	}
	if !st.IsDir() {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("%s 不是目录", dir),
			Hint:   "用 -state 指定一个目录（默认 ./state）",
		}
	}
	if _, err := os.ReadDir(dir); err != nil {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("状态目录 %s 读不了（%v）", dir, err),
			Hint:   "检查目录权限；守护服务要能读到 devices.json",
		}
	}

	// Write probe: create, write, close, delete. No leftover, ever.
	f, err := os.CreateTemp(dir, ".agy-doctor-probe-*")
	if err != nil {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("状态目录 %s 不可写（%v）", dir, err),
			Hint:   "守护服务要往这里写 devices.json 和日志；检查磁盘空间与目录权限",
		}
	}
	probeName := f.Name()
	_, writeErr := f.Write([]byte("agy-bridge doctor probe\n"))
	closeErr := f.Close()
	removeErr := os.Remove(probeName)
	if writeErr != nil || closeErr != nil {
		_ = os.Remove(probeName)
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("状态目录 %s 写不进去（%v）", dir, firstErr(writeErr, closeErr)),
			Hint:   "检查磁盘是否已满，或目录权限",
		}
	}
	if removeErr != nil {
		return checkResult{
			Status: statusWarn,
			Name:   name,
			Detail: fmt.Sprintf("状态目录可写，但探测用的临时文件删不掉（%v）", removeErr),
			Hint:   "手动删掉 " + probeName + "；目录权限可能不正常",
		}
	}

	paired, revoked, err := countPairedDevices(filepath.Join(dir, "devices.json"))
	if err != nil {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("devices.json 解析失败（%v）", err),
			Hint:   "文件可能被写坏了：先备份，再删掉它并重新配对手机",
		}
	}
	detail := fmt.Sprintf("%s 可读可写，已配对 %d 台设备", dir, paired)
	if revoked > 0 {
		detail += fmt.Sprintf("（其中 %d 台已吊销）", revoked)
	}
	return checkResult{
		Status: statusPass,
		Name:   name,
		Detail: detail + "；" + describeLogs(dir),
	}
}

func firstErr(errs ...error) error {
	for _, err := range errs {
		if err != nil {
			return err
		}
	}
	return nil
}

// countPairedDevices reads devices.json read-only and returns how many devices
// are paired. The ids and the secret hashes never leave this function.
func countPairedDevices(path string) (paired, revoked int, err error) {
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return 0, 0, nil
	}
	if err != nil {
		return 0, 0, err
	}
	var list []auth.Device
	if err := json.Unmarshal(b, &list); err != nil {
		return 0, 0, errors.New("不是合法的设备列表")
	}
	for _, dv := range list {
		if dv.ID == "" {
			continue
		}
		paired++
		if dv.Revoked {
			revoked++
		}
	}
	return paired, revoked, nil
}

// describeLogs names the log files that exist and how old they are.
func describeLogs(dir string) string {
	var parts []string
	for _, n := range []string{"bridge.log", "daemon.log"} {
		st, err := os.Stat(filepath.Join(dir, n))
		if err != nil || st.IsDir() {
			continue
		}
		parts = append(parts, fmt.Sprintf("%s 最后更新 %s", n, st.ModTime().Format("2006-01-02 15:04")))
	}
	if len(parts) == 0 {
		return "还没有日志文件"
	}
	return strings.Join(parts, "，")
}

// ---------------------------------------------------------------------------
// 3. agy_cli
// ---------------------------------------------------------------------------

// errACPAuthRequired is the sentinel for the agent's -32000: no credentials on
// this PC yet. The doctor never looks at any credential file to find out — it
// asks the CLI and nothing else.
var errACPAuthRequired = errors.New("agy 还没有登录")

// acpProbe is what the read-only handshake learned.
type acpProbe struct {
	AgentName    string
	AgentVersion string
	Sessions     int
}

func (p acpProbe) describe() string {
	name := strings.TrimSpace(p.AgentName)
	if name == "" {
		return "agy acp"
	}
	if v := strings.TrimSpace(p.AgentVersion); v != "" {
		return name + " " + v
	}
	return name
}

// checkAGYCLI resolves -exe and runs the minimal read-only handshake against it
// using the daemon's argv (`agy acp --app-data-dir antigravity
// --process-per-session`): initialize (no clientInfo), session/list, then kill.
func (d *doctor) checkAGYCLI() checkResult {
	const name = "agy_cli"
	exe, err := resolveExe(d.exe)
	if err != nil {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("找不到 agy 可执行文件 %q（%v）", d.exe, err),
			Hint:   "用 -exe 指定 agy.exe 的完整路径，或把它放进 PATH",
		}
	}

	ctx, cancel := context.WithTimeout(d.ctx, doctorACPRunTimeout)
	defer cancel()
	probe, err := d.probeACP(ctx, exe)
	if err != nil {
		if errors.Is(err, errACPAuthRequired) {
			return checkResult{
				Status: statusFail,
				Name:   name,
				Detail: "agy 还没在这台电脑上登录（ACP 返回 -32000）",
				Hint:   "请先在电脑终端登录一次 agy（在终端执行 agy 完成登录），然后再试",
			}
		}
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: "只读 ACP 握手没成功：" + err.Error(),
			Hint:   "在电脑终端直接跑一次 agy acp --app-data-dir antigravity --process-per-session 看报什么错（daemon 就是这个参数），并确认 -exe 跟 daemon 用的是同一个 agy",
		}
	}
	return checkResult{
		Status: statusPass,
		Name:   name,
		Detail: fmt.Sprintf("%s 只读握手正常，session/list 返回 %d 个会话", probe.describe(), probe.Sessions),
	}
}

// resolveExe turns -exe into an existing file: a path is stat'ed, a bare name
// is looked up in PATH.
func resolveExe(exe string) (string, error) {
	exe = strings.TrimSpace(exe)
	if exe == "" {
		return "", errors.New("路径是空的")
	}
	if strings.ContainsAny(exe, `/\`) || filepath.IsAbs(exe) {
		st, err := os.Stat(exe)
		if err != nil {
			return "", err
		}
		if st.IsDir() {
			return "", errors.New("这是个目录")
		}
		return exe, nil
	}
	return exec.LookPath(exe)
}

// probeACP runs the exact argv the daemon launches and performs the read-only
// handshake. Using protocol.SourceDesktop.ACPArgs() matters: probing a bare
// `agy acp` passes on an agy that rejects --app-data-dir, which is precisely
// the case where every daemon start fails. The child is killed once both calls
// are answered or ctx expires, so a hung agent cannot keep a doctor run (or a
// stray process) alive.
func probeACP(ctx context.Context, exe string) (acpProbe, error) {
	cmd := exec.Command(exe, protocol.SourceDesktop.ACPArgs()...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return acpProbe{}, fmt.Errorf("建不了 stdin 管道：%w", err)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return acpProbe{}, fmt.Errorf("建不了 stdout 管道：%w", err)
	}
	// stderr goes nowhere: the probe only needs the JSON-RPC answers, and
	// reading a live buffer here would race with the child's copier.
	cmd.Stderr = io.Discard
	if err := cmd.Start(); err != nil {
		return acpProbe{}, fmt.Errorf("起不来 agy %s：%w", strings.Join(cmd.Args[1:], " "), err)
	}
	defer func() {
		_ = stdin.Close()
		if cmd.Process != nil {
			_ = cmd.Process.Kill()
		}
		_ = cmd.Wait()
	}()

	type outcome struct {
		probe acpProbe
		err   error
	}
	done := make(chan outcome, 1)
	go func() {
		p, err := acpHandshake(stdout, stdin)
		done <- outcome{probe: p, err: err}
	}()
	select {
	case o := <-done:
		return o.probe, o.err
	case <-ctx.Done():
		return acpProbe{}, fmt.Errorf("ACP 握手 %.0f 秒内没有完成", doctorACPRunTimeout.Seconds())
	}
}

// acpHandshake is the wire part: initialize (no clientInfo, id pinned to 1)
// then session/list, both answered by id.
func acpHandshake(stdout io.Reader, stdin io.Writer) (acpProbe, error) {
	var probe acpProbe
	r := bufio.NewReaderSize(stdout, 1<<16)

	call := func(id int64, method string, params any) (json.RawMessage, error) {
		msg := map[string]any{"jsonrpc": "2.0", "id": id, "method": method, "params": params}
		line, err := json.Marshal(msg)
		if err != nil {
			return nil, err
		}
		if _, err := stdin.Write(append(line, '\n')); err != nil {
			return nil, fmt.Errorf("写 %s 失败：%w", method, err)
		}
		return readACPReply(r, id)
	}

	raw, err := call(1, "initialize", map[string]any{"protocolVersion": 1})
	if err != nil {
		return probe, err
	}
	var init struct {
		AgentInfo struct {
			Name    string `json:"name"`
			Version string `json:"version"`
		} `json:"agentInfo"`
	}
	if json.Unmarshal(raw, &init) == nil {
		probe.AgentName = init.AgentInfo.Name
		probe.AgentVersion = init.AgentInfo.Version
	}

	raw, err = call(2, "session/list", map[string]any{})
	if err != nil {
		return probe, err
	}
	var list struct {
		Sessions []json.RawMessage `json:"sessions"`
	}
	if err := json.Unmarshal(raw, &list); err != nil {
		return probe, errors.New("session/list 的返回看不懂")
	}
	probe.Sessions = len(list.Sessions)
	return probe, nil
}

// readACPReply reads lines until the reply with this id shows up, skipping the
// agent's own notifications and requests.
func readACPReply(r *bufio.Reader, id int64) (json.RawMessage, error) {
	for {
		line, err := r.ReadBytes('\n')
		if line = bytes.TrimSpace(line); len(line) > 0 {
			var msg struct {
				ID     *json.RawMessage `json:"id"`
				Method string           `json:"method"`
				Result json.RawMessage  `json:"result"`
				Error  *struct {
					Code    int    `json:"code"`
					Message string `json:"message"`
				} `json:"error"`
			}
			if json.Unmarshal(line, &msg) == nil && msg.Method == "" && msg.ID != nil {
				var got int64
				if json.Unmarshal(*msg.ID, &got) == nil && got == id {
					if msg.Error != nil {
						if msg.Error.Code == acp.AuthRequiredCode {
							return nil, fmt.Errorf("%w（ACP %d: %s）", errACPAuthRequired, msg.Error.Code, msg.Error.Message)
						}
						return nil, fmt.Errorf("ACP 返回错误 %d: %s", msg.Error.Code, msg.Error.Message)
					}
					if len(msg.Result) == 0 {
						return nil, errors.New("ACP 响应里没有 result")
					}
					return msg.Result, nil
				}
			}
		}
		if err != nil {
			if errors.Is(err, io.EOF) {
				return nil, errors.New("agy acp 还没回应就退出了")
			}
			return nil, fmt.Errorf("读 agy acp 的响应失败：%w", err)
		}
	}
}

// ---------------------------------------------------------------------------
// 4. brain_dirs
// ---------------------------------------------------------------------------

// checkBrainDirs counts session directories under the brain root. It never
// opens a file inside them: the sessions' databases are the daemon's business.
func (d *doctor) checkBrainDirs() checkResult {
	const name = "brain_dirs"
	st, err := os.Stat(d.genDir)
	if err != nil || !st.IsDir() {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("-gen-dir %s 不是能打开的目录", d.genDir),
			Hint:   "用 -gen-dir 指定 Antigravity 数据根目录（默认 %USERPROFILE%\\.gemini）",
		}
	}

	var parts []string
	found := 0
	for _, src := range []protocol.Source{protocol.SourceDesktop} {
		dir := filepath.Join(d.genDir, src.DirName(), "brain")
		entries, err := os.ReadDir(dir)
		if errors.Is(err, os.ErrNotExist) {
			parts = append(parts, src.DirName()+"=无")
			continue
		}
		if err != nil {
			return checkResult{
				Status: statusFail,
				Name:   name,
				Detail: fmt.Sprintf("%s 读不了（%v）", dir, err),
				Hint:   "检查目录权限；读取会话时 daemon 也要能打开它",
			}
		}
		sessions := 0
		for _, e := range entries {
			if e.IsDir() {
				sessions++
			}
		}
		found++
		parts = append(parts, fmt.Sprintf("%s=%d 个会话", src.DirName(), sessions))
	}
	if found == 0 {
		return checkResult{
			Status: statusWarn,
			Name:   name,
			Detail: "brain 目录还没有（agy 还没在这台电脑上跑过）",
			Hint:   "先在电脑上跑一次 agy，会话目录才会出现在 .gemini 下",
		}
	}
	return checkResult{
		Status: statusPass,
		Name:   name,
		Detail: strings.Join(parts, "，"),
	}
}

// ---------------------------------------------------------------------------
// 5. daemon_scripts
// ---------------------------------------------------------------------------

// checkDaemonScripts inspects the Windows daemon script when the repository is
// around. A missing script is not a fault.
func (d *doctor) checkDaemonScripts() checkResult {
	const name = "daemon_scripts"
	path := d.daemonScript
	if path == "" {
		path = findDaemonScript()
	}
	return checkDaemonScriptFile(name, path)
}

// checkDaemonScriptFile reads the script (read-only) and checks the two things
// that break a self-hosted install: a missing UTF-8 BOM, which turns the
// Chinese in the script into mojibake under PowerShell 5.1, and unbalanced
// braces, which mean the file was truncated by a copy or an editor.
func checkDaemonScriptFile(name, path string) checkResult {
	if path == "" {
		return checkResult{
			Status: statusSkip,
			Name:   name,
			Detail: "没找到 " + doctorScriptRelative + "（不在仓库里运行，或部署包没带脚本）",
		}
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return checkResult{
			Status: statusWarn,
			Name:   name,
			Detail: fmt.Sprintf("%s 读不了（%v）", path, err),
			Hint:   "检查文件权限；守护脚本读不了就没法确认它是否完好",
		}
	}
	opens := bytes.Count(b, []byte("{"))
	closes := bytes.Count(b, []byte("}"))
	hasBOM := bytes.HasPrefix(b, []byte{0xef, 0xbb, 0xbf})

	if opens != closes {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("%s 的花括号不配平（{ %d 个 / } %d 个），脚本可能被截断了", path, opens, closes),
			Hint:   "从仓库重新拷一份 deploy/windows-daemon/ 下的脚本，别用会改编码的编辑器保存",
		}
	}
	if !hasBOM {
		return checkResult{
			Status: statusWarn,
			Name:   name,
			Detail: fmt.Sprintf("%s 没有 UTF-8 BOM（花括号 %d/%d 配平）", path, opens, closes),
			Hint:   "PowerShell 5.1 会把没有 BOM 的中文读成乱码；用仓库里的原文件，或另存为带 BOM 的 UTF-8",
		}
	}
	return checkResult{
		Status: statusPass,
		Name:   name,
		Detail: fmt.Sprintf("%s 含 UTF-8 BOM，花括号 %d/%d 配平", filepath.Base(path), opens, closes),
	}
}

// findDaemonScript walks up from the executable and then from the working
// directory looking for the daemon script, so it works both from a checkout
// and from a copied-out exe sitting in the repository.
func findDaemonScript() string {
	var starts []string
	if exe, err := os.Executable(); err == nil {
		starts = append(starts, filepath.Dir(exe))
	}
	if wd, err := os.Getwd(); err == nil {
		starts = append(starts, wd)
	}
	for _, start := range starts {
		dir := start
		for {
			candidate := filepath.Join(dir, filepath.FromSlash(doctorScriptRelative))
			if st, err := os.Stat(candidate); err == nil && !st.IsDir() {
				return candidate
			}
			parent := filepath.Dir(dir)
			if parent == dir {
				break
			}
			dir = parent
		}
	}
	return ""
}

// ---------------------------------------------------------------------------
// 6. public_endpoint
// ---------------------------------------------------------------------------

// checkPublicEndpoint dials the address the phone actually uses and reports the
// leaf certificate's SHA-256. Only runs when -public-url was given.
func (d *doctor) checkPublicEndpoint() checkResult {
	const name = "public_endpoint"
	if strings.TrimSpace(d.publicURL) == "" {
		return checkResult{
			Status: statusSkip,
			Name:   name,
			Detail: "没有传 -public-url，跳过公网连通性与证书指纹检查",
			Hint:   "走公网时加 -public-url https://<公网IP>:<端口> -fp sha256:<叶子证书指纹>",
		}
	}
	base, err := auth.BaseURL(d.publicURL)
	if err != nil {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: "-public-url 不对：" + err.Error(),
			Hint:   "形如 https://1.2.3.4:30443",
		}
	}
	u, err := url.Parse(base)
	if err != nil || u.Host == "" {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: "-public-url 解析不了：" + base,
			Hint:   "形如 https://1.2.3.4:30443",
		}
	}

	// The pin is the verification: a self-signed deployment has no chain any
	// root store would accept, so the leaf is captured here and compared with
	// -fp character by character below. Nothing is sent, only GET health.
	pin := &tlsPin{}
	transport := &http.Transport{}
	if u.Scheme == "https" {
		transport.TLSClientConfig = &tls.Config{
			InsecureSkipVerify:    true,
			VerifyPeerCertificate: pin.capture,
		}
	}
	client := &http.Client{Timeout: doctorPublicTimeout, Transport: transport}

	resp, err := client.Get(base + "/api/v1/health")
	if err != nil {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("连不上 %s（%v）", base, err),
			Hint:   "检查公网端口转发、防火墙，以及电脑上的 agy-bridge serve 是否在跑",
		}
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	healthy := resp.StatusCode == http.StatusOK && healthOK(body)

	leaf := pin.leaf()
	if leaf == nil {
		if d.fp != "" {
			return checkResult{
				Status: statusFail,
				Name:   name,
				Detail: base + " 不是 https，没有证书指纹可以比对",
				Hint:   "公网部署应该走 https，并用 -fp 锁定证书",
			}
		}
		if !healthy {
			return checkResult{
				Status: statusFail,
				Name:   name,
				Detail: fmt.Sprintf("%s 返回 HTTP %d，不是 agy-bridge 的健康响应", base, resp.StatusCode),
				Hint:   "确认 -public-url 指到的是 agy-bridge 的端口",
			}
		}
		return checkResult{
			Status: statusWarn,
			Name:   name,
			Detail: base + " 健康响应正常，但地址不是 https（没有 TLS 指纹可报）",
			Hint:   "公网部署建议上 https，并把 -fp 和 -public-url 一起传给 pair",
		}
	}

	got := auth.LeafFingerprint(leaf.Raw)
	if strings.TrimSpace(d.fp) == "" {
		if !healthy {
			return checkResult{
				Status: statusFail,
				Name:   name,
				Detail: fmt.Sprintf("%s 返回 HTTP %d，不是 agy-bridge 的健康响应（叶子证书指纹 %s）", base, resp.StatusCode, got),
				Hint:   "确认 -public-url 指到的是 agy-bridge 的端口",
			}
		}
		return checkResult{
			Status: statusPass,
			Name:   name,
			Detail: fmt.Sprintf("公网健康响应正常，叶子证书指纹 %s（没传 -fp，未比对）", got),
			Hint:   "把这个 -fp " + got + " 和 -public-url 一起传给 pair，手机就只认这张证书",
		}
	}

	want, err := auth.CanonicalFingerprint(d.fp)
	if err != nil {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: "-fp 格式不对：" + err.Error(),
			Hint:   "形如 sha256:<64 位十六进制>；证书本身的指纹是 " + got,
		}
	}
	if want != got {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("证书指纹不匹配：-fp 是 %s，公网证书实际是 %s", want, got),
			Hint:   "确认 -fp 是这台服务器当前叶子证书的指纹；换证书或换机器之后要重新 pair",
		}
	}
	if !healthy {
		return checkResult{
			Status: statusFail,
			Name:   name,
			Detail: fmt.Sprintf("证书指纹匹配（%s），但 /api/v1/health 返回 HTTP %d，不是 agy-bridge 的响应", got, resp.StatusCode),
			Hint:   "确认公网地址转发到的是 agy-bridge 的端口",
		}
	}
	return checkResult{
		Status: statusPass,
		Name:   name,
		Detail: fmt.Sprintf("公网健康响应正常，证书指纹匹配（%s）", got),
	}
}

// tlsPin keeps the first certificate the server sent.
type tlsPin struct {
	mu   sync.Mutex
	cert *x509.Certificate
}

func (p *tlsPin) capture(rawCerts [][]byte, _ [][]*x509.Certificate) error {
	if len(rawCerts) == 0 {
		return nil
	}
	cert, err := x509.ParseCertificate(rawCerts[0])
	if err != nil {
		return nil // the fingerprint check reports the mismatch instead
	}
	p.mu.Lock()
	p.cert = cert
	p.mu.Unlock()
	return nil
}

func (p *tlsPin) leaf() *x509.Certificate {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.cert
}

// ---------------------------------------------------------------------------
// output
// ---------------------------------------------------------------------------

// renderDoctorText prints the one-screen human report: `[PASS] name - detail`,
// the hint underneath when there is one, and a summary at the end.
func renderDoctorText(w io.Writer, rep doctorReport) {
	fmt.Fprintf(w, "agy-bridge doctor %s\n\n", rep.Version)
	var pass, warn, fail, skip int
	for _, c := range rep.Checks {
		switch c.Status {
		case statusPass:
			pass++
		case statusWarn:
			warn++
		case statusFail:
			fail++
		case statusSkip:
			skip++
		}
		label := "[" + strings.ToUpper(c.Status) + "]"
		fmt.Fprintf(w, "%-6s %-15s - %s\n", label, c.Name, c.Detail)
		if c.Hint != "" {
			fmt.Fprintf(w, "%s 提示: %s\n", strings.Repeat(" ", 6), c.Hint)
		}
	}
	fmt.Fprintf(w, "\n汇总: %d 通过, %d 警告, %d 失败, %d 跳过（共 %d 项）\n",
		pass, warn, fail, skip, len(rep.Checks))
	if fail > 0 {
		fmt.Fprintf(w, "结论: 有 %d 项必须修的问题，按上面的提示处理后重跑 agy-bridge doctor。\n", fail)
	} else {
		fmt.Fprintln(w, "结论: 没有必须修的问题。")
	}
}

// writeDoctorJSON prints the machine-readable report.
func writeDoctorJSON(w io.Writer, rep doctorReport) {
	b, err := json.MarshalIndent(rep, "", "  ")
	if err != nil {
		fmt.Fprintln(w, `{"checks":[],"ok":false}`)
		return
	}
	fmt.Fprintf(w, "%s\n", b)
}
