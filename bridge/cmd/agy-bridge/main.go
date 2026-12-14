// Command agy-bridge is the Windows host daemon for the agy-android phone app.
//
// Subcommands:
//
//	serve    run the HTTP/WebSocket daemon (default when no subcommand is given)
//	pair     open a 60-second pairing window and print the code, the pairing
//	         URI and a scannable QR code in the terminal
//	revoke   revoke one device, or every device with --all
//	devices  list paired devices
//
// The daemon never writes to stdout except through the log file: stdout is
// reserved for the JSON-RPC of the `agy acp` children it spawns.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/bridge/internal/artifacts"
	"agy-android/bridge/internal/auth"
	"agy-android/bridge/internal/monitor"
	"agy-android/bridge/internal/qrterm"
	"agy-android/bridge/internal/server"
)

const version = "1.6.0"

func main() {
	args := os.Args[1:]
	cmd := "serve"
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		cmd = args[0]
		args = args[1:]
	}
	switch cmd {
	case "serve":
		serve(args)
	case "pair":
		pairCmd(args)
	case "revoke":
		revokeCmd(args)
	case "devices":
		devicesCmd(args)
	case "doctor":
		doctorCmd(args)
	case "version", "-v", "--version":
		fmt.Println("agy-bridge", version)
	case "help", "-h", "--help":
		usage(os.Stdout)
	default:
		fmt.Fprintf(os.Stderr, "未知子命令 %q\n\n", cmd)
		usage(os.Stderr)
		os.Exit(2)
	}
}

func usage(w io.Writer) {
	fmt.Fprint(w, `agy-bridge — agy-android 宿主机守护服务

用法:
  agy-bridge serve   [-addr 127.0.0.1:18766] [-state DIR] [-gen-dir DIR] [-exe PATH] [-idle 10m]
  agy-bridge pair    [-state DIR] [-addr 127.0.0.1:18766] [-public-url URL] [-fp sha256:<hex>]
                     [-qr] [-qr-plain]
  agy-bridge devices [-state DIR]
  agy-bridge revoke  [-state DIR] <deviceId> | --all
  agy-bridge doctor  [-addr 127.0.0.1:18766] [-state DIR] [-gen-dir DIR] [-exe PATH]
                     [-public-url URL] [-fp sha256:<hex>] [-json]

默认只监听 127.0.0.1:18766；除 /api/v1/health 与 60 秒配对窗口外，
所有请求都必须带 X-Device-Id / X-Timestamp / X-Nonce / X-Signature。

pair 会打印一个可扫的二维码和配对 URI：
  agy://pair?url=<地址>&code=<6位码>[&fp=sha256:<证书指纹>]
走了公网自签证书那条线时，加 -public-url https://<公网IP>:<端口> 和
-fp sha256:<叶子证书指纹>，手机扫一次就把地址、配对码和指纹全填好。
`)
}

// ---------------------------------------------------------------------------
// flags
// ---------------------------------------------------------------------------

type commonFlags struct {
	state string
}

func newFlags(name string) (*flag.FlagSet, *commonFlags) {
	fs := flag.NewFlagSet(name, flag.ExitOnError)
	c := &commonFlags{}
	fs.StringVar(&c.state, "state", defaultStateDir(), "状态目录（设备库、待审批、上传附件、日志）")
	return fs, c
}

func defaultStateDir() string {
	if v := os.Getenv("AGY_BRIDGE_STATE"); v != "" {
		return v
	}
	return "state"
}

func defaultGenDir() string {
	if v := os.Getenv("AGY_GEN_DIR"); v != "" {
		return v
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return ".gemini"
	}
	return filepath.Join(home, ".gemini")
}

func defaultExe() string {
	if v := os.Getenv("AGY_EXE"); v != "" {
		return v
	}
	if runtime.GOOS == "windows" {
		return "agy.exe"
	}
	return "agy"
}

// ---------------------------------------------------------------------------
// serve
// ---------------------------------------------------------------------------

func serve(args []string) {
	fs, common := newFlags("serve")
	addr := fs.String("addr", server.DefaultAddr, "监听地址（默认仅本机回环）")
	genDir := fs.String("gen-dir", defaultGenDir(), "Antigravity 数据根目录（默认 %USERPROFILE%\\.gemini）")
	exe := fs.String("exe", defaultExe(), "agy 可执行文件")
	idle := fs.Duration("idle", 10*time.Minute, "ACP 进程空闲回收时间")
	hostName := fs.String("host-name", "", "meta 里给手机看的主机名（默认环境变量 AGY_HOST_NAME 或本机名）")
	logPath := fs.String("log", "", "日志文件（默认 <state>/bridge.log）")
	approvalPolicy := fs.String("approval-policy", string(acp.ApprovalFollowDesktop),
		"命令审批策略: follow_desktop（默认，跟随桌面端 config.json）/ ask（总是弹窗）/ auto（总是放行）")
	skipPermissions := fs.Bool("skip-permissions", false,
		"透传 --dangerously-skip-permissions 给 agy acp（绕过所有审批，慎用）")
	_ = fs.Parse(args)

	if _, err := acp.ParseApprovalMode(*approvalPolicy); err != nil {
		fatal("%v", err)
	}

	if err := os.MkdirAll(common.state, 0o700); err != nil {
		fatal("无法创建状态目录: %v", err)
	}
	if *logPath == "" {
		*logPath = filepath.Join(common.state, "bridge.log")
	}
	lf, err := os.OpenFile(*logPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		fatal("无法打开日志文件: %v", err)
	}
	defer lf.Close()
	logger := log.New(io.MultiWriter(lf, os.Stderr), "", log.LstdFlags|log.Lmicroseconds)

	// -skip-permissions makes agy auto-approve on its own, so the bridge's
	// high-risk guard only sees requests the agent still sends. Say that out
	// loud, especially when it silently overrides an explicit -approval-policy.
	if *skipPermissions {
		policySet := false
		fs.Visit(func(f *flag.Flag) {
			if f.Name == "approval-policy" {
				policySet = true
			}
		})
		if policySet {
			logger.Printf("[approval-policy] WARN: -skip-permissions 覆盖了显式 -approval-policy=%s；agy 自身跳过审批，桥接的高危黑名单对不再上送的请求失效", *approvalPolicy)
		} else {
			logger.Printf("[approval-policy] WARN: -skip-permissions 已开启；agy 自身跳过审批，桥接的高危黑名单对不再上送的请求失效")
		}
	}

	store, err := auth.NewStore(common.state)
	if err != nil {
		fatal("加载设备库失败: %v", err)
	}

	manager := acp.NewManager(acp.Options{
		Exe:             *exe,
		GenDir:          *genDir,
		StateDir:        common.state,
		IdleTimeout:     *idle,
		Logger:          logger,
		ApprovalPolicy:  *approvalPolicy,
		SkipPermissions: *skipPermissions,
	})
	defer manager.Close()
	manager.Start()

	thumbStore := artifacts.New(*genDir)
	thumbStore.SetThumbDir(filepath.Join(common.state, "thumbs"))

	srv := server.New(server.Config{
		Addr:      *addr,
		StateDir:  common.state,
		GenDir:    *genDir,
		Auth:      store,
		Engine:    manager,
		Monitor:   monitor.New(*genDir, *exe),
		Artifacts: thumbStore,
		Logger:    logger,
		AppName:   "agy-bridge",
		HostName:  *hostName,
		Version:   version,

		ApprovalPolicy: manager.ApprovalPolicySummary,
	})
	manager.SetSink(srv.Hub().Emit)

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()

	logger.Printf("agy-bridge %s: gen-dir=%s exe=%s state=%s", version, *genDir, *exe, common.state)
	if err := srv.ListenAndServe(ctx); err != nil {
		logger.Printf("服务退出: %v", err)
		fatal("服务启动失败: %v", err)
	}
	logger.Printf("已停止")
}

// ---------------------------------------------------------------------------
// pair / revoke / devices
// ---------------------------------------------------------------------------

func pairCmd(args []string) {
	fs, common := newFlags("pair")
	addr := fs.String("addr", server.DefaultAddr, "宿主监听地址；没有 -public-url 时用它拼配对地址")
	publicURL := fs.String("public-url", "", "手机实际要连的地址，如 https://1.2.3.4:30443（公网 NAT 高位端口）")
	fp := fs.String("fp", "", "自签证书的叶子证书 SHA-256 指纹（sha256:<hex>），会写进配对 URI")
	qr := fs.Bool("qr", true, "在终端渲染可扫的二维码")
	qrPlain := fs.Bool("qr-plain", false, "二维码不输出 ANSI 底色（老终端 / 重定向到文件时用）")
	_ = fs.Parse(args)

	if err := os.MkdirAll(common.state, 0o700); err != nil {
		fatal("无法创建状态目录: %v", err)
	}
	store, err := auth.NewStore(common.state)
	if err != nil {
		fatal("加载设备库失败: %v", err)
	}
	w, err := store.OpenWindow()
	if err != nil {
		fatal("生成配对码失败: %v", err)
	}

	// The address the phone should dial: what -public-url says, or the
	// loopback the ADB route reaches.
	base := *publicURL
	if strings.TrimSpace(base) == "" {
		base = "http://" + *addr
	}
	base, err = auth.BaseURL(base)
	if err != nil {
		fatal("配对地址不对: %v", err)
	}
	uri, err := auth.PairURI(base, w.Code, *fp)
	if err != nil {
		fatal("生成配对 URI 失败: %v", err)
	}

	ttl := time.Until(time.UnixMilli(w.ExpiresAtMs)).Round(time.Second)
	if ttl < 0 {
		ttl = 0
	}
	fmt.Printf("\n配对码    %s\n", w.Code)
	fmt.Printf("有效期    %s（一次性，配对成功即失效）\n", ttl)
	fmt.Printf("地址      %s\n", base)
	if *fp != "" {
		canon, _ := auth.CanonicalFingerprint(*fp)
		fmt.Printf("TLS       %s（只认这张证书）\n", canon)
	}
	fmt.Printf("配对 URI  %s\n", uri)

	if *qr {
		color := !*qrPlain && colorTerminal()
		panel, err := qrterm.Render(uri, qrterm.Options{Color: color})
		if err != nil {
			// The code and the URI above are enough to pair by hand; a
			// terminal that cannot draw the code must not cost the user
			// the pairing window.
			fmt.Fprintf(os.Stderr, "\n（二维码画不出来：%v；用上面的 6 位码配对）\n", err)
		} else {
			fmt.Println()
			fmt.Print(panel)
			if !color {
				fmt.Println("（深色终端里二维码是反色的。扫不动就把窗口换成浅色，或去掉 -qr-plain）")
			}
		}
	}
	fmt.Println("手机「连接 → 配对这台手机」：扫码，或粘贴上面的配对 URI / 6 位码。")
	fmt.Println("守护服务需要保持在运行状态（agy-bridge serve）。")
}

// colorTerminal reports whether ANSI black-on-white will render: a real
// terminal, not a pipe, and a terminal that speaks SGR. Windows Terminal
// sets WT_SESSION; mintty and friends set TERM. A legacy cmd window sets
// neither and prints escapes literally, so it gets the plain blocks.
func colorTerminal() bool {
	if os.Getenv("NO_COLOR") != "" || os.Getenv("TERM") == "dumb" {
		return false
	}
	st, err := os.Stdout.Stat()
	if err != nil || st.Mode()&os.ModeCharDevice == 0 {
		return false // redirected to a file or a pipe
	}
	if runtime.GOOS == "windows" {
		return os.Getenv("WT_SESSION") != "" || os.Getenv("TERM") != "" ||
			os.Getenv("TERM_PROGRAM") != "" || os.Getenv("ANSICON") != ""
	}
	return true
}

func revokeCmd(args []string) {
	fs, common := newFlags("revoke")
	all := fs.Bool("all", false, "吊销全部设备")
	_ = fs.Parse(args)

	store, err := auth.NewStore(common.state)
	if err != nil {
		fatal("加载设备库失败: %v", err)
	}
	id := ""
	if !*all {
		if fs.NArg() == 0 {
			fmt.Fprintln(os.Stderr, "用法: agy-bridge revoke <deviceId> | --all")
			os.Exit(2)
		}
		id = fs.Arg(0)
	}
	n, err := store.Revoke(id)
	if err != nil {
		fatal("%v", err)
	}
	if n == 0 {
		fmt.Println("没有需要吊销的设备")
		return
	}
	if *all {
		fmt.Printf("已吊销 %d 台设备，旧密钥立即失效\n", n)
	} else {
		fmt.Printf("已吊销设备 %s\n", id)
	}
}

func devicesCmd(args []string) {
	fs, common := newFlags("devices")
	_ = fs.Parse(args)

	store, err := auth.NewStore(common.state)
	if err != nil {
		fatal("加载设备库失败: %v", err)
	}
	list := store.List()
	if len(list) == 0 {
		fmt.Println("还没有配对过任何设备。在电脑上执行 agy-bridge pair 打开配对窗口。")
		return
	}
	fmt.Printf("%-26s  %-20s  %-6s  %s\n", "DEVICE ID", "NAME", "状态", "最近使用")
	for _, d := range list {
		state := "有效"
		if d.Revoked {
			state = "已吊销"
		}
		last := "-"
		if d.LastSeenMs > 0 {
			last = time.UnixMilli(d.LastSeenMs).Format("2006-01-02 15:04")
		}
		fmt.Printf("%-26s  %-20s  %-6s  %s\n", d.ID, d.Name, state, last)
	}
}

func fatal(format string, a ...any) {
	fmt.Fprintf(os.Stderr, format+"\n", a...)
	os.Exit(1)
}

var _ = errors.New
