// Tests for `agy-bridge doctor`.
//
// The ACP handshake is exercised two ways so `go test` stays honest on
// Windows: the doctor struct takes an injectable probeACPFunc for the status
// mapping, and TestMain doubles the test binary as a fake `agy acp` agent
// (the classic helper-process pattern) so the real subprocess path — resolve
// the exe, spawn it, write initialize, read the reply, kill it — is covered
// without shell scripts or real credentials.
package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"

	"agy-android/bridge/internal/auth"
)

// fakeACPEnv, when set, turns this test binary into a fake `agy acp` agent.
const fakeACPEnv = "AGY_DOCTOR_FAKE_ACP"

// fakeArgvEnv, when set to a path, makes the fake agent dump its own argv[1:]
// there — the only way to prove which argv the doctor actually spawned.
const fakeArgvEnv = "AGY_DOCTOR_FAKE_ARGV"

// fake ACP modes.
const (
	fakeModeOK        = "ok"         // initialize + session/list succeed
	fakeModeAuth      = "auth"       // session/list answers -32000
	fakeModeAuthInit  = "auth-init"  // initialize answers -32000
	fakeModeMute      = "mute"       // reads forever, never answers
	fakeModeExitEarly = "exit-early" // dies without answering
)

const fakeSessionCount = 3

func TestMain(m *testing.M) {
	if mode := os.Getenv(fakeACPEnv); mode != "" {
		os.Exit(runFakeACPAgent(mode, os.Stdin, os.Stdout))
	}
	os.Exit(m.Run())
}

// runFakeACPAgent speaks just enough JSON-RPC for the doctor's read-only
// handshake. It never touches the network; the only file it writes is the argv
// dump under fakeArgvEnv, and only when a test asks for it.
func runFakeACPAgent(mode string, stdin *os.File, stdout *os.File) int {
	if path := os.Getenv(fakeArgvEnv); path != "" {
		_ = os.WriteFile(path, []byte(strings.Join(os.Args[1:], " ")), 0o600)
	}
	if mode == fakeModeExitEarly {
		return 0
	}
	if mode == fakeModeMute {
		// Swallow everything and never answer, so the timeout path is the
		// only way out of the probe.
		for {
			if _, err := stdin.Read(make([]byte, 4096)); err != nil {
				time.Sleep(20 * time.Millisecond)
			}
		}
	}
	in := bufio.NewReader(stdin)
	enc := json.NewEncoder(stdout)
	reply := func(id json.RawMessage, payload map[string]any) {
		_ = enc.Encode(map[string]any{"jsonrpc": "2.0", "id": id, "result": payload})
	}
	replyErr := func(id json.RawMessage, code int, msg string) {
		_ = enc.Encode(map[string]any{"jsonrpc": "2.0", "id": id, "error": map[string]any{"code": code, "message": msg}})
	}

	for {
		line, err := in.ReadBytes('\n')
		if trimmed := bytes.TrimSpace(line); len(trimmed) > 0 {
			var msg struct {
				ID     json.RawMessage `json:"id"`
				Method string          `json:"method"`
			}
			if json.Unmarshal(trimmed, &msg) == nil && len(msg.ID) > 0 {
				switch msg.Method {
				case "initialize":
					if mode == fakeModeAuthInit {
						replyErr(msg.ID, -32000, "Authentication required")
						break
					}
					reply(msg.ID, map[string]any{
						"protocolVersion": 1,
						"agentInfo":       map[string]any{"name": "fake agy", "version": "9.9.9"},
					})
				case "session/list":
					if mode == fakeModeAuth {
						replyErr(msg.ID, -32000, "Authentication required")
						break
					}
					sessions := make([]any, 0, fakeSessionCount)
					for i := 0; i < fakeSessionCount; i++ {
						sessions = append(sessions, map[string]any{
							"sessionId": "fake-session-" + strings.Repeat("x", i+1),
							"title":     "会话",
						})
					}
					reply(msg.ID, map[string]any{"sessions": sessions})
				}
			}
		}
		if err != nil {
			if mode == fakeModeMute {
				// Keep the process alive without ever answering, so the
				// timeout path can be observed.
				time.Sleep(50 * time.Millisecond)
				continue
			}
			return 0
		}
	}
}

// ---------------------------------------------------------------------------
// fixtures
// ---------------------------------------------------------------------------

// healthyServer answers /api/v1/health exactly like the daemon.
func healthyServer(t *testing.T) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/health" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	t.Cleanup(srv.Close)
	return srv
}

// impostorServer is some other process holding the port: 200, but not us.
func impostorServer(t *testing.T) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/plain")
		_, _ = w.Write([]byte("hello from something else\n"))
	}))
	t.Cleanup(srv.Close)
	return srv
}

// closedAddr returns an address nothing listens on any more.
func closedAddr(t *testing.T) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("监听一个空端口: %v", err)
	}
	addr := ln.Addr().String()
	if err := ln.Close(); err != nil {
		t.Fatalf("关掉空端口: %v", err)
	}
	return addr
}

func hostOf(t *testing.T, srv *httptest.Server) string {
	t.Helper()
	u := strings.TrimPrefix(srv.URL, "http://")
	u = strings.TrimPrefix(u, "https://")
	return u
}

// seedStateDir builds a state directory with a devices.json and a log.
func seedStateDir(t *testing.T, devices []auth.Device) string {
	t.Helper()
	dir := t.TempDir()
	b, err := json.MarshalIndent(devices, "", "  ")
	if err != nil {
		t.Fatalf("序列化 devices.json: %v", err)
	}
	if err := os.WriteFile(filepath.Join(dir, "devices.json"), b, 0o600); err != nil {
		t.Fatalf("写 devices.json: %v", err)
	}
	if err := os.WriteFile(filepath.Join(dir, "bridge.log"), []byte("listening on http://127.0.0.1:18766\n"), 0o600); err != nil {
		t.Fatalf("写 bridge.log: %v", err)
	}
	return dir
}

// seedGenDir builds the brain root with session directories.
func seedGenDir(t *testing.T) string {
	t.Helper()
	gen := t.TempDir()
	for _, session := range []string{"sess-one", "sess-two"} {
		if err := os.MkdirAll(filepath.Join(gen, "antigravity", "brain", session), 0o755); err != nil {
			t.Fatalf("建 brain 目录: %v", err)
		}
	}
	return gen
}

// testExe is this test binary, which TestMain turns into a fake acp agent.
func testExe(t *testing.T) string {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Fatalf("拿到测试可执行文件路径: %v", err)
	}
	return exe
}

// goodScript is a minimal daemon script with the BOM and balanced braces.
func goodScript(t *testing.T) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "agy-daemon.ps1")
	body := append([]byte{0xef, 0xbb, 0xbf}, []byte("# 守护脚本\nif ($x) {\n  Write-Host \"启动\"\n}\n")...)
	if err := os.WriteFile(path, body, 0o600); err != nil {
		t.Fatalf("写脚本: %v", err)
	}
	return path
}

// newDoctor builds a doctor whose checks are all expected to pass.
func newDoctor(t *testing.T, srv *httptest.Server) *doctor {
	t.Helper()
	t.Setenv(fakeACPEnv, fakeModeOK)
	return &doctor{
		addr:         hostOf(t, srv),
		stateDir:     seedStateDir(t, []auth.Device{{ID: "dev-1", Name: "Pixel"}}),
		genDir:       seedGenDir(t),
		exe:          testExe(t),
		daemonScript: goodScript(t),
		ctx:          context.Background(),
		probeACP:     probeACP,
	}
}

func checkByName(t *testing.T, rep doctorReport, name string) checkResult {
	t.Helper()
	for _, c := range rep.Checks {
		if c.Name == name {
			return c
		}
	}
	t.Fatalf("报告里没有 %q 这一项：%+v", name, rep.Checks)
	return checkResult{}
}

// doctorArgv is the flag set for a full run through runDoctor.
func doctorArgv(t *testing.T, srv *httptest.Server, stateDir, genDir, exe string, extra ...string) []string {
	t.Helper()
	args := []string{
		"-addr", hostOf(t, srv),
		"-state", stateDir,
		"-gen-dir", genDir,
		"-exe", exe,
	}
	return append(args, extra...)
}

// ---------------------------------------------------------------------------
// 全绿
// ---------------------------------------------------------------------------

func TestDoctorAllGreen(t *testing.T) {
	t.Setenv(fakeACPEnv, fakeModeOK)
	srv := healthyServer(t)
	stateDir := seedStateDir(t, []auth.Device{{ID: "dev-1", Name: "Pixel"}})
	genDir := seedGenDir(t)

	var out bytes.Buffer
	code := runDoctor(doctorArgv(t, srv, stateDir, genDir, testExe(t)), &out)
	if code != 0 {
		t.Fatalf("全绿时退出码 = %d，想要 0\n%s", code, out.String())
	}
	text := out.String()
	for _, want := range []string{
		"[PASS] bridge_port",
		"[PASS] state_dir",
		"[PASS] agy_cli",
		"[PASS] brain_dirs",
		"[SKIP] public_endpoint",
		"汇总:",
		"结论: 没有必须修的问题。",
		"agy-bridge doctor " + version,
	} {
		if !strings.Contains(text, want) {
			t.Fatalf("输出里少了 %q\n%s", want, text)
		}
	}
	// Every check is hermetic (no PATH lookups, no ffmpeg), so a [WARN] or
	// [FAIL] anywhere is a real fault.
	for _, line := range strings.Split(text, "\n") {
		if strings.Contains(line, "[FAIL]") || strings.Contains(line, "[WARN]") {
			t.Fatalf("全绿时不该出现 FAIL/WARN: %q\n%s", line, text)
		}
	}
}

func TestDoctorReportShapeAllGreen(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	rep := d.run()

	if !rep.OK {
		t.Fatalf("想要 ok=true，报告是 %+v", rep.Checks)
	}
	if rep.Version != version {
		t.Fatalf("version = %q，想要 %q", rep.Version, version)
	}
	wantNames := []string{"bridge_port", "state_dir", "agy_cli", "brain_dirs", "daemon_scripts", "public_endpoint"}
	if len(rep.Checks) != len(wantNames) {
		t.Fatalf("检查项 %d 个，想要 %d 个", len(rep.Checks), len(wantNames))
	}
	for i, want := range wantNames {
		if rep.Checks[i].Name != want {
			t.Fatalf("第 %d 项是 %q，想要 %q", i, rep.Checks[i].Name, want)
		}
		if rep.Checks[i].Status != statusPass && rep.Checks[i].Status != statusSkip {
			t.Fatalf("%s 的状态是 %q，全绿时只允许 pass/skip（%s）", want, rep.Checks[i].Status, rep.Checks[i].Detail)
		}
	}
	// The fake agent reports its own identity and session count.
	if cli := checkByName(t, rep, "agy_cli"); !strings.Contains(cli.Detail, "fake agy 9.9.9") ||
		!strings.Contains(cli.Detail, "3 个会话") {
		t.Fatalf("agy_cli 的 detail 没反映握手结果: %q", cli.Detail)
	}
	if st := checkByName(t, rep, "state_dir"); !strings.Contains(st.Detail, "已配对 1 台设备") {
		t.Fatalf("state_dir 的 detail 不对: %q", st.Detail)
	}
	if br := checkByName(t, rep, "brain_dirs"); strings.Count(br.Detail, "2 个会话") != 1 ||
		!strings.Contains(br.Detail, "antigravity=2 个会话") {
		t.Fatalf("brain_dirs 应该数到 antigravity 的 2 个会话: %q", br.Detail)
	}
}

// ---------------------------------------------------------------------------
// bridge_port
// ---------------------------------------------------------------------------

func TestDoctorPortHeldByOtherProcess(t *testing.T) {
	t.Setenv(fakeACPEnv, fakeModeOK)
	srv := impostorServer(t)
	stateDir := seedStateDir(t, []auth.Device{{ID: "dev-1"}})

	var out bytes.Buffer
	code := runDoctor(doctorArgv(t, srv, stateDir, seedGenDir(t), testExe(t)), &out)
	if code != 1 {
		t.Fatalf("端口被别人占着时退出码 = %d，想要 1\n%s", code, out.String())
	}
	text := out.String()
	if !strings.Contains(text, "[FAIL] bridge_port") {
		t.Fatalf("想要 bridge_port 失败\n%s", text)
	}
	if !strings.Contains(text, "占用") {
		t.Fatalf("失败项应该点明端口被占用\n%s", text)
	}
	if !strings.Contains(text, "提示:") {
		t.Fatalf("失败项应该带 hint\n%s", text)
	}
}

func TestDoctorPortNotListeningIsWarn(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	d.addr = closedAddr(t)
	res := d.checkBridgePort()
	if res.Status != statusWarn {
		t.Fatalf("服务没起时状态 = %q，想要 warn（%s）", res.Status, res.Detail)
	}
	if res.Hint == "" {
		t.Fatal("warn 也该给出下一步提示")
	}
}

func TestDoctorPortNonHealthBodyIsFail(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	d.addr = hostOf(t, impostorServer(t))
	res := d.checkBridgePort()
	if res.Status != statusFail {
		t.Fatalf("状态 = %q，想要 fail（%s）", res.Status, res.Detail)
	}
	if !strings.Contains(res.Detail, "别的进程") {
		t.Fatalf("detail 应该说明是别的进程: %q", res.Detail)
	}
}

// TestDoctorNeverProbes18765 is a guard on the code itself: 18765 belongs to
// other software, so the doctor must never name it.
func TestDoctorNeverProbes18765(t *testing.T) {
	src, err := os.ReadFile("doctor.go")
	if err != nil {
		t.Fatalf("读 doctor.go: %v", err)
	}
	if bytes.Contains(src, []byte("18765")) {
		t.Fatal("doctor.go 里出现了 18765：体检只许探测 -addr 指定的端口")
	}
}

// ---------------------------------------------------------------------------
// state_dir
// ---------------------------------------------------------------------------

func TestDoctorStateDirMissing(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	missing := filepath.Join(t.TempDir(), "state-that-was-never-made")
	d.stateDir = missing

	res := d.checkStateDir()
	if res.Status != statusWarn {
		t.Fatalf("状态目录缺失时 = %q，想要 warn（%s）", res.Status, res.Detail)
	}
	if !strings.Contains(res.Detail, "还不存在") {
		t.Fatalf("detail 应该说目录不存在: %q", res.Detail)
	}
	if res.Hint == "" {
		t.Fatal("缺目录时要给 hint")
	}
	// Read-only: the check must not create the directory it was asked about.
	if _, err := os.Stat(missing); !os.IsNotExist(err) {
		t.Fatalf("体检把状态目录建出来了: err=%v", err)
	}
}

func TestDoctorStateDirLeavesNoProbeFile(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	before, err := os.ReadDir(d.stateDir)
	if err != nil {
		t.Fatalf("读状态目录: %v", err)
	}
	res := d.checkStateDir()
	if res.Status != statusPass {
		t.Fatalf("状态 = %q，想要 pass（%s）", res.Status, res.Detail)
	}
	after, err := os.ReadDir(d.stateDir)
	if err != nil {
		t.Fatalf("再读状态目录: %v", err)
	}
	if len(after) != len(before) {
		t.Fatalf("写探测留下了垃圾：之前 %d 个文件，之后 %d 个", len(before), len(after))
	}
	for _, e := range after {
		if strings.HasPrefix(e.Name(), ".agy-doctor-probe") {
			t.Fatalf("写探测的临时文件还在: %s", e.Name())
		}
	}
}

func TestDoctorStateDirBrokenDevicesFile(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	if err := os.WriteFile(filepath.Join(d.stateDir, "devices.json"), []byte("{not json"), 0o600); err != nil {
		t.Fatalf("写坏 devices.json: %v", err)
	}
	res := d.checkStateDir()
	if res.Status != statusFail {
		t.Fatalf("devices.json 坏了却是 %q，想要 fail", res.Status)
	}
}

func TestCountPairedDevices(t *testing.T) {
	dir := t.TempDir()
	missing := filepath.Join(dir, "devices.json")
	if paired, revoked, err := countPairedDevices(missing); paired != 0 || revoked != 0 || err != nil {
		t.Fatalf("没有文件时 = (%d,%d,%v)，想要 (0,0,nil)", paired, revoked, err)
	}

	devices := []auth.Device{
		{ID: "dev-1", Name: "Pixel", SecretHash: strings.Repeat("ab", 32)},
		{ID: "dev-2", Name: "Tablet", SecretHash: strings.Repeat("cd", 32), Revoked: true},
		{ID: "", Name: "没有 id 的半条记录"},
	}
	b, _ := json.Marshal(devices)
	if err := os.WriteFile(missing, b, 0o600); err != nil {
		t.Fatalf("写 devices.json: %v", err)
	}
	paired, revoked, err := countPairedDevices(missing)
	if err != nil {
		t.Fatalf("countPairedDevices: %v", err)
	}
	if paired != 2 || revoked != 1 {
		t.Fatalf("数出来 (%d,%d)，想要 (2,1)", paired, revoked)
	}
}

// ---------------------------------------------------------------------------
// agy_cli
// ---------------------------------------------------------------------------

func TestDoctorACPAuthRequired(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	t.Setenv(fakeACPEnv, fakeModeAuth) // after newDoctor: it seeds the green mode
	d.probeACP = probeACP

	res := d.checkAGYCLI()
	if res.Status != statusFail {
		t.Fatalf("-32000 时状态 = %q，想要 fail（%s）", res.Status, res.Detail)
	}
	if !strings.Contains(res.Hint, "请先在电脑终端登录一次 agy") {
		t.Fatalf("hint 应该是让用户先登录: %q", res.Hint)
	}
	if !strings.Contains(res.Detail, "-32000") {
		t.Fatalf("detail 应该说清是 -32000: %q", res.Detail)
	}
}

func TestDoctorACPAuthRequiredOnInitialize(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	t.Setenv(fakeACPEnv, fakeModeAuthInit)
	d.probeACP = probeACP

	res := d.checkAGYCLI()
	if res.Status != statusFail || !strings.Contains(res.Hint, "请先在电脑终端登录一次 agy") {
		t.Fatalf("initialize 上的 -32000 应该同样判成没登录: %+v", res)
	}
}

func TestDoctorACPMissingExe(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	d.exe = filepath.Join(t.TempDir(), "没有这个文件", "agy.exe")
	d.probeACP = func(context.Context, string) (acpProbe, error) {
		t.Fatal("exe 都不存在，不该去起 ACP")
		return acpProbe{}, nil
	}
	res := d.checkAGYCLI()
	if res.Status != statusFail || !strings.Contains(res.Detail, "找不到") {
		t.Fatalf("缺 exe 时 = %+v", res)
	}
}

func TestACPProbeSucceedsThroughSubprocess(t *testing.T) {
	t.Setenv(fakeACPEnv, fakeModeOK)
	ctx, cancel := context.WithTimeout(context.Background(), doctorACPRunTimeout)
	defer cancel()
	probe, err := probeACP(ctx, testExe(t))
	if err != nil {
		t.Fatalf("probeACP: %v", err)
	}
	if probe.Sessions != fakeSessionCount {
		t.Fatalf("数到 %d 个会话，想要 %d", probe.Sessions, fakeSessionCount)
	}
	if probe.AgentName != "fake agy" || probe.AgentVersion != "9.9.9" {
		t.Fatalf("agentInfo = %q %q", probe.AgentName, probe.AgentVersion)
	}
}

// TestACPProbeSpawnsTheDaemonArgv pins P3-1: the doctor must probe with the
// argv the daemon actually runs. A bare `agy acp` probe passes on an agy that
// rejects --app-data-dir, so the diagnostic would report green while every
// daemon start fails.
func TestACPProbeSpawnsTheDaemonArgv(t *testing.T) {
	argvFile := filepath.Join(t.TempDir(), "argv.txt")
	t.Setenv(fakeACPEnv, fakeModeOK)
	t.Setenv(fakeArgvEnv, argvFile)
	ctx, cancel := context.WithTimeout(context.Background(), doctorACPRunTimeout)
	defer cancel()
	if _, err := probeACP(ctx, testExe(t)); err != nil {
		t.Fatalf("probeACP: %v", err)
	}
	b, err := os.ReadFile(argvFile)
	if err != nil {
		t.Fatalf("假 agent 没留下 argv：%v", err)
	}
	want := "acp --app-data-dir antigravity --process-per-session"
	if got := strings.TrimSpace(string(b)); got != want {
		t.Fatalf("探测参数 = %q，想要 %q", got, want)
	}
}

func TestACPProbeTimesOutOnMuteAgent(t *testing.T) {
	t.Setenv(fakeACPEnv, fakeModeMute)
	ctx, cancel := context.WithTimeout(context.Background(), 400*time.Millisecond)
	defer cancel()
	start := time.Now()
	if _, err := probeACP(ctx, testExe(t)); err == nil {
		t.Fatal("对不作声的 agent 应该超时报错")
	}
	if elapsed := time.Since(start); elapsed > 5*time.Second {
		t.Fatalf("超时用了 %s，子进程没被及时收掉", elapsed)
	}
}

func TestACPProbeAgentExitsWithoutAnswer(t *testing.T) {
	t.Setenv(fakeACPEnv, fakeModeExitEarly)
	ctx, cancel := context.WithTimeout(context.Background(), doctorACPRunTimeout)
	defer cancel()
	if _, err := probeACP(ctx, testExe(t)); err == nil {
		t.Fatal("agent 直接退出时应该报错")
	}
}

func TestACPHandshakeRejectsGarbage(t *testing.T) {
	var out bytes.Buffer
	// The agent answers with something that is not JSON-RPC, then closes.
	if _, err := acpHandshake(strings.NewReader("this is not json\n\x00\x01\n"), &out); err == nil {
		t.Fatal("看不懂的响应应该报错")
	}
}

// ---------------------------------------------------------------------------
// brain_dirs
// ---------------------------------------------------------------------------

func TestDoctorBrainDirs(t *testing.T) {
	gen := t.TempDir()
	d := &doctor{genDir: gen, ctx: context.Background()}
	if res := d.checkBrainDirs(); res.Status != statusWarn {
		t.Fatalf("brain 目录还没有时 = %q，想要 warn（%s）", res.Status, res.Detail)
	}

	for _, session := range []string{"a", "b", "c"} {
		if err := os.MkdirAll(filepath.Join(gen, "antigravity", "brain", session), 0o755); err != nil {
			t.Fatalf("建 brain 目录: %v", err)
		}
	}
	res := d.checkBrainDirs()
	if res.Status != statusPass {
		t.Fatalf("brain 目录存在时 = %q，想要 pass（%s）", res.Status, res.Detail)
	}
	if !strings.Contains(res.Detail, "antigravity=3 个会话") {
		t.Fatalf("detail 应该数到 3 个会话: %q", res.Detail)
	}

	d.genDir = filepath.Join(gen, "没有这个根目录")
	if res := d.checkBrainDirs(); res.Status != statusFail {
		t.Fatalf("-gen-dir 不存在时 = %q，想要 fail（%s）", res.Status, res.Detail)
	}
}

// ---------------------------------------------------------------------------
// daemon_scripts
// ---------------------------------------------------------------------------

func TestCheckDaemonScriptFile(t *testing.T) {
	bom := []byte{0xef, 0xbb, 0xbf}

	t.Run("missing is skip", func(t *testing.T) {
		res := checkDaemonScriptFile("daemon_scripts", "")
		if res.Status != statusSkip {
			t.Fatalf("状态 = %q，想要 skip", res.Status)
		}
	})

	t.Run("good script passes", func(t *testing.T) {
		path := filepath.Join(t.TempDir(), "agy-daemon.ps1")
		body := append(append([]byte{}, bom...), []byte("# 守护\nif ($a) {\n  Write-Host \"启动\"\n}\n")...)
		if err := os.WriteFile(path, body, 0o600); err != nil {
			t.Fatalf("写脚本: %v", err)
		}
		res := checkDaemonScriptFile("daemon_scripts", path)
		if res.Status != statusPass {
			t.Fatalf("状态 = %q，想要 pass（%s）", res.Status, res.Detail)
		}
		if !strings.Contains(res.Detail, "BOM") {
			t.Fatalf("detail 应该提到 BOM: %q", res.Detail)
		}
	})

	t.Run("no BOM is warn", func(t *testing.T) {
		path := filepath.Join(t.TempDir(), "agy-daemon.ps1")
		if err := os.WriteFile(path, []byte("# 守护\nif ($a) {\n}\n"), 0o600); err != nil {
			t.Fatalf("写脚本: %v", err)
		}
		res := checkDaemonScriptFile("daemon_scripts", path)
		if res.Status != statusWarn {
			t.Fatalf("状态 = %q，想要 warn（%s）", res.Status, res.Detail)
		}
		if res.Hint == "" {
			t.Fatal("缺 BOM 要给 hint")
		}
	})

	t.Run("unbalanced braces fail", func(t *testing.T) {
		path := filepath.Join(t.TempDir(), "agy-daemon.ps1")
		body := append(append([]byte{}, bom...), []byte("if ($a) {\n  Write-Host \"启动\"\n")...)
		if err := os.WriteFile(path, body, 0o600); err != nil {
			t.Fatalf("写脚本: %v", err)
		}
		res := checkDaemonScriptFile("daemon_scripts", path)
		if res.Status != statusFail {
			t.Fatalf("状态 = %q，想要 fail（%s）", res.Status, res.Detail)
		}
		if !strings.Contains(res.Detail, "配平") {
			t.Fatalf("detail 应该说花括号不配平: %q", res.Detail)
		}
	})
}

func TestFindDaemonScriptWalksUpFromHere(t *testing.T) {
	path := findDaemonScript()
	if path == "" {
		t.Skip("当前目录不在仓库里，找不到脚本属正常")
	}
	if !strings.HasSuffix(filepath.ToSlash(path), "/deploy/windows-daemon/agy-daemon.ps1") {
		t.Fatalf("找到的路径不对: %s", path)
	}
	if st, err := os.Stat(path); err != nil || st.IsDir() {
		t.Fatalf("找到的路径打不开: %v", err)
	}
}

// ---------------------------------------------------------------------------
// public_endpoint
// ---------------------------------------------------------------------------

// tlsHealthServer serves health over a self-signed TLS certificate.
func tlsHealthServer(t *testing.T) *httptest.Server {
	t.Helper()
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/health" {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestDoctorPublicEndpointFingerprintMatch(t *testing.T) {
	srv := tlsHealthServer(t)
	want := auth.LeafFingerprint(srv.Certificate().Raw)

	d := newDoctor(t, healthyServer(t))
	d.publicURL = srv.URL
	d.fp = want

	res := d.checkPublicEndpoint()
	if res.Status != statusPass {
		t.Fatalf("指纹一致时 = %q，想要 pass（%s / %s）", res.Status, res.Detail, res.Hint)
	}
	if !strings.Contains(res.Detail, "匹配") {
		t.Fatalf("detail 应该明确报匹配: %q", res.Detail)
	}
	if !strings.Contains(res.Detail, want) {
		t.Fatalf("detail 应该带上指纹 %s: %q", want, res.Detail)
	}
}

func TestDoctorPublicEndpointFingerprintMismatch(t *testing.T) {
	srv := tlsHealthServer(t)
	actual := auth.LeafFingerprint(srv.Certificate().Raw)
	// Flip one hex digit: same length, different certificate.
	other := []byte(actual)
	if other[len(other)-1] == '0' {
		other[len(other)-1] = '1'
	} else {
		other[len(other)-1] = '0'
	}

	d := newDoctor(t, healthyServer(t))
	d.publicURL = srv.URL
	d.fp = string(other)

	res := d.checkPublicEndpoint()
	if res.Status != statusFail {
		t.Fatalf("指纹不一致时 = %q，想要 fail（%s）", res.Status, res.Detail)
	}
	if !strings.Contains(res.Detail, "不匹配") {
		t.Fatalf("detail 应该明确报不匹配: %q", res.Detail)
	}
	if !strings.Contains(res.Detail, actual) {
		t.Fatalf("detail 应该报出实际指纹 %s: %q", actual, res.Detail)
	}
	if res.Hint == "" {
		t.Fatal("指纹不匹配要给 hint")
	}
}

func TestDoctorPublicEndpointWithoutPin(t *testing.T) {
	srv := tlsHealthServer(t)
	actual := auth.LeafFingerprint(srv.Certificate().Raw)

	d := newDoctor(t, healthyServer(t))
	d.publicURL = srv.URL

	res := d.checkPublicEndpoint()
	if res.Status != statusPass {
		t.Fatalf("没传 -fp 时 = %q，想要 pass（%s）", res.Status, res.Detail)
	}
	if !strings.Contains(res.Detail, actual) {
		t.Fatalf("detail 应该报出叶子证书指纹 %s: %q", actual, res.Detail)
	}
	if !strings.Contains(res.Detail, "未比对") {
		t.Fatalf("detail 应该说明没有比对: %q", res.Detail)
	}
}

func TestDoctorPublicEndpointSkippedWithoutURL(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	res := d.checkPublicEndpoint()
	if res.Status != statusSkip {
		t.Fatalf("没传 -public-url 时 = %q，想要 skip", res.Status)
	}
}

func TestDoctorPublicEndpointUnreachable(t *testing.T) {
	d := newDoctor(t, healthyServer(t))
	d.publicURL = "https://" + closedAddr(t)
	res := d.checkPublicEndpoint()
	if res.Status != statusFail {
		t.Fatalf("公网连不上时 = %q，想要 fail（%s）", res.Status, res.Detail)
	}
}

func TestDoctorPublicEndpointHTTPWithoutPinGiven(t *testing.T) {
	srv := healthyServer(t)
	d := newDoctor(t, healthyServer(t))
	d.publicURL = srv.URL // plain http: no certificate to compare
	d.fp = auth.LeafFingerprint([]byte("nothing"))

	res := d.checkPublicEndpoint()
	if res.Status != statusFail {
		t.Fatalf("给了 -fp 但地址不是 https 时 = %q，想要 fail（%s）", res.Status, res.Detail)
	}
}

// ---------------------------------------------------------------------------
// -json
// ---------------------------------------------------------------------------

func TestDoctorJSONShape(t *testing.T) {
	t.Setenv(fakeACPEnv, fakeModeOK)
	srv := healthyServer(t)
	stateDir := seedStateDir(t, []auth.Device{{ID: "dev-1"}})

	var out bytes.Buffer
	code := runDoctor(doctorArgv(t, srv, stateDir, seedGenDir(t), testExe(t), "-json"), &out)
	if code != 0 {
		t.Fatalf("退出码 = %d，想要 0\n%s", code, out.String())
	}

	var got struct {
		Checks []struct {
			Status string `json:"status"`
			Name   string `json:"name"`
			Detail string `json:"detail"`
			Hint   string `json:"hint"`
		} `json:"checks"`
		OK      *bool  `json:"ok"`
		Version string `json:"version"`
	}
	dec := json.NewDecoder(bytes.NewReader(out.Bytes()))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&got); err != nil {
		t.Fatalf("-json 输出解析不了: %v\n%s", err, out.String())
	}
	if got.OK == nil {
		t.Fatalf("-json 里缺 ok 字段\n%s", out.String())
	}
	if !*got.OK {
		t.Fatalf("ok = false，想要 true\n%s", out.String())
	}
	if got.Version != version {
		t.Fatalf("version = %q，想要 %q", got.Version, version)
	}
	if len(got.Checks) != 6 {
		t.Fatalf("checks 有 %d 项，想要 6 项", len(got.Checks))
	}
	valid := map[string]bool{statusPass: true, statusWarn: true, statusFail: true, statusSkip: true}
	for _, c := range got.Checks {
		if !valid[c.Status] {
			t.Fatalf("%q 的 status 是 %q，不在 pass/warn/fail/skip 里", c.Name, c.Status)
		}
		if c.Name == "" || c.Detail == "" {
			t.Fatalf("检查项字段不全: %+v", c)
		}
	}
	// Every check carries the hint key even when it is empty.
	if !strings.Contains(out.String(), `"hint"`) {
		t.Fatalf("-json 里缺 hint 字段\n%s", out.String())
	}
}

func TestDoctorJSONOKFalseOnFailure(t *testing.T) {
	t.Setenv(fakeACPEnv, fakeModeAuth)
	srv := healthyServer(t)
	stateDir := seedStateDir(t, nil)

	var out bytes.Buffer
	if code := runDoctor(doctorArgv(t, srv, stateDir, seedGenDir(t), testExe(t), "-json"), &out); code != 1 {
		t.Fatalf("有 fail 时退出码 = %d，想要 1\n%s", code, out.String())
	}
	var got struct {
		OK bool `json:"ok"`
	}
	if err := json.Unmarshal(out.Bytes(), &got); err != nil {
		t.Fatalf("解析 -json: %v", err)
	}
	if got.OK {
		t.Fatal("有 fail 时 ok 应该是 false")
	}
}

// ---------------------------------------------------------------------------
// zero leak
// ---------------------------------------------------------------------------

// TestDoctorLeaksNothing pairs a state dir holding realistic secrets with a
// full run, then greps everything the user could see.
func TestDoctorLeaksNothing(t *testing.T) {
	const deviceID = "7f3a9c1e2b4d60889a0b1c2d3e"
	secretHash := strings.Repeat("3f", 32)

	t.Setenv(fakeACPEnv, fakeModeOK)
	srv := healthyServer(t)
	stateDir := seedStateDir(t, []auth.Device{
		{ID: deviceID, Name: "Pixel 8", SecretHash: secretHash, CreatedAtMs: 1765000000000},
		{ID: "0a1b2c3d4e5f60718293a4b5c6", Name: "老手机", SecretHash: strings.Repeat("9e", 32), Revoked: true},
	})
	genDir := seedGenDir(t)

	var text, jsonOut bytes.Buffer
	if code := runDoctor(doctorArgv(t, srv, stateDir, genDir, testExe(t)), &text); code != 0 {
		t.Fatalf("退出码 = %d\n%s", code, text.String())
	}
	if code := runDoctor(doctorArgv(t, srv, stateDir, genDir, testExe(t), "-json"), &jsonOut); code != 0 {
		t.Fatalf("-json 退出码 = %d\n%s", code, jsonOut.String())
	}

	// Something that looks like a credential dropped right after a token word.
	tokenHex := regexp.MustCompile(`(?i)token[^0-9a-f]{0,8}[0-9a-f]{16,}`)

	for name, out := range map[string]string{"text": text.String(), "json": jsonOut.String()} {
		for _, forbidden := range []string{
			secretHash,
			strings.Repeat("9e", 32),
			deviceID,
			"0a1b2c3d4e5f60718293a4b5c6",
			"secretHash",
		} {
			if strings.Contains(out, forbidden) {
				t.Fatalf("%s 输出泄露了 %q\n%s", name, forbidden, out)
			}
		}
		if m := tokenHex.FindString(out); m != "" {
			t.Fatalf("%s 输出里出现了 token 后面的十六进制串: %q\n%s", name, m, out)
		}
		// Only the count may be reported.
		if !strings.Contains(out, "2 台设备") {
			t.Fatalf("%s 输出应该只报数量\n%s", name, out)
		}
	}
}

// TestDoctorSourceHasNoCredentialWords guards the file itself: the doctor must
// not even name a credential file, so nothing can tempt it into reading one.
func TestDoctorSourceHasNoCredentialWords(t *testing.T) {
	src, err := os.ReadFile("doctor.go")
	if err != nil {
		t.Fatalf("读 doctor.go: %v", err)
	}
	lower := strings.ToLower(string(src))
	for _, word := range []string{"oauth" + "_creds", "antigravity-oauth" + "-token"} {
		if strings.Contains(lower, word) {
			t.Fatalf("doctor.go 里出现了凭据文件名 %q", word)
		}
	}
}
