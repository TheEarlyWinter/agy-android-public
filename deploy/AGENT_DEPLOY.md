# AI Agent 自动部署手册（`AGENT_DEPLOY.md`）

本文档专为 **AI 编程/桌面代理**（Antigravity、Claude Code、Codex、OpenCode、Cursor 等）编写。用户只需把本仓库链接和本文档交给你，即可由你在宿主机上一步步完成 `agy-bridge` 的部署、体检、线路打通与手机扫码/URI 配对。

> **致用户**：把下面这句话直接发给你电脑上的 AI Agent 即可：
>
> ```text
> 请阅读 https://github.com/TheEarlyWinter/agy-android-public/blob/main/deploy/AGENT_DEPLOY.md 并严格按其中的步骤与红线，帮我在这台电脑上部署 agy-bridge 并完成手机配对。
> ```

---

## 一、最终验收标准（什么叫部署完成）

满足以下全部条件，才算完成交付：

1. 宿主机 `agy-bridge` 正在后台稳定运行（默认监听 `127.0.0.1:18766`，或用户确认的自定义端口/地址），且 `GET http://127.0.0.1:<port>/api/v1/health` 返回 `{"ok":true}`。
2. `./agy-bridge doctor`（传入与 `serve` 一致的 `-addr`、`-state`、`-exe`）关键项无阻断错误。
3. 用户选定的接入线路（Tailscale / 局域网 / USB-ADB / 公网 VPS）实际连通。
4. 用户手机已安装同版本 `agy-android-public-<version>.apk` 并完成配对，`./agy-bridge devices -state <STATE_DIR>` 显示至少 1 台已绑定设备。

---

## 二、Agent 绝对红线（不可违背）

1. **严禁擅自决定接入方式**：必须先向用户确认选哪种接入方式（Step 1），再做网络配置。
2. **严禁未经许可暴露明文公网/局域网端口**：默认只绑 `127.0.0.1:18766`；只有用户明确选择「同 Wi-Fi 局域网直连」并确认当前为受信任私网时，才允许传 `-addr 0.0.0.0:<port>` 或修改防火墙规则；**绝不可**对 `tailscale` 使用 `--funnel`。
3. **严禁触碰无关进程与端口**：如果 `18766` 已被其他程序占用，**绝不强杀该进程**；改为向用户说明并换用空闲端口（如 `18767`），同时在 `serve`、`doctor`、`pair` 和反代/ADB 映射中保持端口一致。
4. **严禁读取或泄露隐私与凭据**：绝不读取、打印或上传用户的 OAuth Token、`~/.gemini` 下的官方 `.db` 数据库、SSH 私钥、VPS 密码或任何无关文件；公网 `frpc` 配置必须落盘到 `*.local.*` 文件，绝不提交到任何 Git 仓库。
5. **严禁污染真实对话**：切勿向用户已有的 Antigravity 真实会话发送测试消息。
6. **强制显式传一致的 `-state` 目录**：`serve`、`doctor`、`pair`、`devices`、`revoke` 必须使用**同一个绝对路径**的 `-state <STATE_DIR>`（否则配对码与设备库会写进不同目录导致 401）。

---

## 三、标准执行流程（Step 0 → Step 5）

### Step 0 · 只读环境侦测（不修改系统）

在宿主机执行只读检查并汇总给用户：

1. **系统与架构**：识别 `OS`（Windows / macOS / Linux）和 `ARCH`（`amd64` / `arm64`）。
2. **检查 `agy` 可执行文件**：
   - Windows：检查 `where.exe agy`、`%LOCALAPPDATA%\agy\bin\agy.exe`
   - macOS / Linux：检查 `which agy`、`~/.local/bin/agy`
   - 若找不到，**暂停并请用户提供 Antigravity `agy` 路径**（或确认已安装并登录 Antigravity 桌面端）。
3. **检查 Antigravity 数据目录**：确认 `~/.gemini`（Windows 为 `%USERPROFILE%\.gemini`）存在。
4. **检查端口 `18766`**：确认 `127.0.0.1:18766` 当前是否空闲。
5. **检查可选工具**：`tailscale`、`adb`、`go` 是否可用（仅用于给用户推荐最省心的接入方案）。

---

### Step 1 · 请用户拍板接入方式（发 1 轮简洁选择题后等待回复）

把侦测结果简短告知用户，并请用户二选一/四选一：

- **A. Tailscale 免费异地 HTTPS（推荐）**：电脑与手机装 Tailscale 登录同一账号，出门 5G 也能连、自动 HTTPS、零服务器费用、不暴露公网端口。
- **B. 同 Wi-Fi 局域网直连（最快）**：仅限自家信任 Wi-Fi，2 分钟连上，不支持出门 5G。
- **C. USB / ADB 反向代理**：插数据线直连电脑，适合开发联调。
- **D. 自建公网 VPS 隧道（frp + Caddy/Nginx）**：已有云服务器，想纯公网 5G 直连（有域名自动 HTTPS，或无域名 IP + 叶子证书 SHA-256 指纹锁定）。

同时确认安装目录（建议默认值）：
- Windows：`%USERPROFILE%\agy-bridge\`（状态目录 `%USERPROFILE%\agy-bridge\state`）
- macOS / Linux：`~/.local/share/agy-bridge/`（状态目录 `~/.local/share/agy-bridge/state`）

---

### Step 2 · 下载并校验官方 Release 产物

优先从 GitHub Releases 下载与手机端**同版本号**的预编译文件（`https://github.com/TheEarlyWinter/agy-android-public/releases/latest`）：

| 平台 | 需要下载的文件 |
|---|---|
| Android 手机（9.0+ / arm64-v8a） | `agy-android-public-<ver>.apk` |
| Windows x64 | `agy-bridge-<ver>-windows-amd64.exe` |
| macOS Apple Silicon (M1–M4) | `agy-bridge-<ver>-darwin-arm64` |
| macOS Intel | `agy-bridge-<ver>-darwin-amd64` |
| Linux x64 | `agy-bridge-<ver>-linux-amd64` |
| 校验文件 | `SHA256SUMS.txt` |

执行步骤：
1. 下载对应平台的 `agy-bridge` 二进制、`agy-android-public-<ver>.apk` 与 `SHA256SUMS.txt`。
2. **逐字节核对 SHA-256**（必须与 `SHA256SUMS.txt` 一致，不匹配则中止并告知用户）。
3. 将宿主机二进制放到安装目录并重命名为 `agy-bridge.exe`（Windows）或 `agy-bridge`（macOS / Linux）：
   - macOS / Linux 执行 `chmod +x ./agy-bridge`；
   - macOS 若首次运行被 Gatekeeper 拦截，经用户同意后执行 `xattr -d com.apple.quarantine ./agy-bridge`。
4. 把下载好的 `agy-android-public-<ver>.apk` 路径告诉用户（若用户已插 USB 且开着调试，征得同意后可直接 `adb install -r` 安装），请用户装好 App 但先停在「设置与连接 → 配对这台手机」页面。

> 如果用户明确要求从源码构建，先确认本机有 Go 1.24+，再按仓库根目录 `README.md` 的源码编译命令在 `bridge/` 中 `go build -trimpath -o agy-bridge ./cmd/agy-bridge`。

---

### Step 3 · 启动 `agy-bridge`、跑 `doctor` 并打通所选线路

下文用 `<BIN>` 表示 `agy-bridge` 完整路径，`<STATE>` 表示状态目录绝对路径，`<PORT>` 默认 `18766`（如若 `agy` 不在 `PATH`，所有命令追加 `-exe <AGY_PATH>`）。

#### 1) 先跑只读体检（可选先查环境）
```bash
<BIN> doctor -addr 127.0.0.1:<PORT> -state <STATE>
```
此时 `bridge` 尚未启动，`doctor` 会提示端口未监听，但能先核实 `agy` 路径与 `~/.gemini` 目录正常。

#### 2) 按用户所选方案启动并配置线路

- **方案 A（Tailscale Serve，推荐）**：
  1. 后台启动桥接（仅监听回环）：
     ```bash
     <BIN> serve -addr 127.0.0.1:<PORT> -state <STATE>
     ```
  2. 确认本机已登录 Tailscale（`tailscale status`），如未登录请用户先在桌面完成登录并在 Tailscale Admin Console → DNS 中开启 MagicDNS 与 HTTPS Certificates。
  3. 挂载本机回环到 Tailnet HTTPS（**切勿加 `--funnel`**）：
     ```bash
     tailscale serve --bg --https=443 http://127.0.0.1:<PORT>
     tailscale serve status
     ```
  4. 提取输出的 `https://<host>.tailxxxx.ts.net` 作为 `<PUBLIC_URL>`。

- **方案 B（同 Wi-Fi 局域网直连）**：
  1. 仅在用户明确确认当前为自家信任 Wi-Fi 后，启动桥接监听局域网：
     ```bash
     <BIN> serve -addr 0.0.0.0:<PORT> -state <STATE>
     ```
  2. 查询电脑局域网 IPv4（如 `192.168.1.5`），拼出 `<PUBLIC_URL> = http://<LAN_IP>:<PORT>`。
  3. 如宿主机防火墙拦截入站 TCP `<PORT>`，**先告知用户并征得同意**再放行专用网络（Private）入站规则。

- **方案 C（USB / ADB 反向代理）**：
  1. 后台启动桥接（仅监听回环）：
     ```bash
     <BIN> serve -addr 127.0.0.1:<PORT> -state <STATE>
     ```
  2. 执行反向映射：
     ```bash
     adb reverse tcp:<PORT> tcp:<PORT>
     ```
  3. `<PUBLIC_URL>` 留空（`pair` 默认生成 `http://127.0.0.1:<PORT>`）。

- **方案 D（自建公网 VPS + frp）**：
  1. 后台启动桥接（仅监听回环）：
     ```bash
     <BIN> serve -addr 127.0.0.1:<PORT> -state <STATE>
     ```
  2. 参照 `deploy/README.md` 方式 4 与 `deploy/vps-tunnel/` 模板配置 `frps.toml`（确保 `proxyBindAddr = "127.0.0.1"`）、本地 `frpc.local.toml` 及反代（Caddy `flush_interval -1` 或 Nginx `proxy_buffering off`；若用 Cloudflare 必须关橙云）。
  3. 有域名时记 `<PUBLIC_URL> = https://<domain>`；无域名 IP+自签证书时额外算好叶子证书指纹 `<FP>`：
     ```bash
     openssl x509 -in fullchain.pem -outform der | sha256sum
     ```

#### 3) 验证桥接健康
确认 `http://127.0.0.1:<PORT>/api/v1/health` 返回 `{"ok":true}`，再跑一次：
```bash
<BIN> doctor -addr 127.0.0.1:<PORT> -state <STATE>
```
（若有 `<PUBLIC_URL>` 与 `<FP>`，可追加 `-public-url <PUBLIC_URL>` 和 `-fp sha256:<FP>` 一并端到端测通。）

---

### Step 4 · 触发 60 秒配对窗口并完成绑定

> **关键时机**：配对码有效期仅 **60 秒**且一次性失效。请先确认用户手机已经装好 APK 并停留在「设置与连接 → 配对这台手机」页面，再执行下面命令！

```bash
# 方案 A / B / D（有域名）
<BIN> pair -state <STATE> -addr 127.0.0.1:<PORT> -public-url <PUBLIC_URL> -qr-plain

# 方案 D（无域名 IP + 自签证书指纹锁定）
<BIN> pair -state <STATE> -addr 127.0.0.1:<PORT> -public-url <PUBLIC_URL> -fp sha256:<FP> -qr-plain

# 方案 C（USB / ADB）
<BIN> pair -state <STATE> -addr 127.0.0.1:<PORT> -qr-plain
```

**向用户展示结果时的注意事项**：
- Agent 聊天窗口在深色背景下渲染字符二维码可能反色不好扫，因此**务必把输出里的三项明文清晰发给用户**：
  1. **配对 URI**（`agy://pair?...` —— 手机端可直接粘贴，一次性自动填好地址、6 位码和证书指纹）
  2. **6 位配对码** 与 **服务地址**（以及自签模式下的 `sha256:...` 指纹）
  3. 如在 Windows/macOS 桌面环境且用户想扫码，也可以给用户一条可直接粘贴到自己本机浅色终端运行的 `pair` 命令。
- 若 60 秒过期，重新执行一次 `pair` 即可生成新码。

配对完成后，运行：
```bash
<BIN> devices -state <STATE>
```
确认新设备出现在列表中。

---

### Step 5 · 可选开机自启 & 最终交付回执

1. 询问用户是否需要配置**后台常驻 / 开机自启**：
   - Windows：参考 `deploy/windows-daemon/install-autostart.ps1`（计划任务静默守护，崩溃 5 秒自拉起）
   - Linux：参考 `deploy/README.md` 中的 `systemd --user` 模板
   - macOS：参考 `deploy/README.md` 中的 `launchd` `LaunchAgents` 模板
2. 给用户输出一份简短清晰的结果回执：
   - 桥接版本与安装路径、状态目录 `<STATE>`
   - 当前监听地址与手机接入 URL
   - 已绑定设备列表（`devices` 输出）
   - 两个使用小贴士：
     - 电脑端必须保持开机在线才能收发新消息；
     - 手机新建或续写的记录，在电脑上重启一次 Antigravity 桌面端即可刷新显示；
     - 后续升级版本时，手机 APK 与电脑 `agy-bridge` 需保持同版本号同步更新。

---

## 四、Agent 常见故障自愈对照表

| 症状 | 根因 | 正确处理 |
|---|---|---|
| `doctor` 提示找不到 `agy` / `agy.exe` | Antigravity 不在 `PATH` | 定位本机 `agy` 完整路径，在 `serve`/`doctor` 中显式传 `-exe <路径>` 或设置环境变量 `AGY_EXE` |
| `bind: address already in use` | `18766` 已被占用 | **不要杀无关进程**；换空闲端口如 `18767` 并同步更新线路与 `pair` 参数 |
| 手机配对报 `401` 或「配对码无效」 | ① 超过 60 秒过期；② `serve` 与 `pair` 的 `-state` 目录不一致；③ 手机与电脑时钟偏差 > 60 秒 | 统一传入绝对路径 `-state <STATE>`，核对系统时间，重新生成 60 秒配对码 |
| 局域网手机探活超时 | 桥接只监听了 `127.0.0.1`，或系统防火墙拦了入站 | 确认为信任私网后改用 `-addr 0.0.0.0:<PORT>`，并请用户放行私有网络防火墙 |
| Tailscale 返回证书错误或连不上 | 未在 Tailscale Admin Console 开 HTTPS Certificates，或手机未登录同一 Tailnet | 引导用户在 Tailscale 控制台打开 MagicDNS + HTTPS，并用 `tailscale ping <phone>` 验证互通 |
| 公网流式回复一整段卡顿弹出 | 反代开启了响应缓冲，或域名套了 Cloudflare 橙云 | Nginx 确认 `proxy_buffering off`，Caddy 确认 `flush_interval -1`，关闭 Cloudflare 橙云代理 |
| macOS 提示「无法验证开发者」 | 下载文件带 `com.apple.quarantine` 属性 | 经用户同意后执行 `xattr -d com.apple.quarantine ./agy-bridge` |
