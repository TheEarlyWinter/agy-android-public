# 接入与部署指南（四合一）

`agy-bridge` 默认只监听本机回环 **`127.0.0.1:18766`**。以下四种接入方式仅负责把手机端请求转发到该端口；无论走哪条线路，应用层都强制执行 **HMAC-SHA256 + 时间戳 + Nonce 防重放** 鉴权，不降低任何安全要求。

手机端支持同时配置多条线路，默认开启 **「自动择优」**（并发探活 `/api/v1/health`，单条超时 2000ms，按优先级与延迟自动选最快链路；在 Wi-Fi 与 5G 之间切换时自动重连并补拉挂起审批）。

---

## 四种方式怎么选

| 方式 | 适用场景 | 难度 | 费用 | 支持出门 5G | 传输加密 |
|---|---|---|---|---|---|
| **1. 同 Wi-Fi 局域网** | 在家/宿舍同一路由器，最快体验 | 极低（2 分钟） | 免费 | 否 | 明文（仅限信任内网） |
| **2. Tailscale Serve（推荐）** | 日常通勤、出门 5G、免买服务器 | 低（5 分钟） | 免费 | **是** | **自动 HTTPS（Let's Encrypt）** |
| **3. USB / ADB 反向代理** | 开发者联调、连线即用 | 低（2 分钟） | 免费 | 否 | USB 隧道 |
| **4. 公网 VPS 隧道（frp）** | 无 Tailscale 环境、自有云服务器 | 进阶（15 分钟） | 需自有 VPS | **是** | **HTTPS（域名 CA 或自签指纹 Pinning）** |

---

## 前置检查（所有方式通用）

1. 电脑上已安装并登录 Antigravity 桌面端，且能运行 `agy`。
2. 跑一次体检确认本机环境就绪（Windows 用 `agy-bridge.exe`，macOS / Linux 用 `./agy-bridge`）：

```bash
# 查看状态（若 agy 不在 PATH 里，追加 -exe <agy完整路径>）
./agy-bridge doctor
```

常用全局参数：
- `-addr`：监听地址，默认 `127.0.0.1:18766`
- `-state`：状态目录（存设备列表、审批队列、附件、日志），默认当前目录下 `state/`（也可用环境变量 `AGY_BRIDGE_STATE`）
- `-exe`：`agy` 可执行文件路径（默认 Windows 为 `agy.exe`，macOS/Linux 为 `agy`，也可用环境变量 `AGY_EXE`）
- `-approval-policy`：审批策略，支持 `follow_desktop`（默认，跟随桌面端）、`ask`（总是弹窗）、`auto`（自动放行，高危命令仍拦截）

---

## 方式 1 · 同 Wi-Fi 局域网直连（最快体验）

> 安全提醒：仅在**自己信任的家庭局域网**中使用。请勿在咖啡厅、校园公共 Wi-Fi 或公司内网开启 `0.0.0.0` 明文监听；公共网络请改用方式 2 或方式 4。

1. **查电脑的局域网 IP**：
   - Windows PowerShell：`ipconfig | findstr IPv4`（例如 `192.168.1.5`）
   - macOS / Linux：`ifconfig` 或 `ip addr`
2. **启动桥接监听局域网**：
   ```bash
   ./agy-bridge serve -addr 0.0.0.0:18766
   ```
   > 首次启动时若系统弹出防火墙提示，请允许私有网络（Private Network）访问 `18766` 端口。
3. **另开一个终端生成配对二维码**（60 秒有效）：
   ```bash
   ./agy-bridge pair -public-url http://192.168.1.5:18766
   ```
4. **手机端扫码**：打开 App → 设置与连接 → 扫码配对，扫终端二维码即可直接连通。

---

## 方式 2 · Tailscale Serve 异地直连（强烈推荐）

`agy-bridge` 始终只监听 `127.0.0.1:18766`，由 Tailscale 在本机把它暴露为你私有 Tailnet 内的 HTTPS 地址——**零公网端口暴露、无需公网 IP、无需买域名、自动签发 HTTPS 证书**。

1. 在电脑和手机上分别安装 [Tailscale](https://tailscale.com/) 并登录同一个账号。
2. 确认 Tailscale 控制台已开启 **MagicDNS** 与 **HTTPS Certificates**（Tailscale Admin Console → DNS）。
3. 电脑端执行：
   ```bash
   # 1) 启动桥接（保持仅监听 127.0.0.1）
   ./agy-bridge serve -addr 127.0.0.1:18766

   # 2) 另开终端：把 18766 映射到 Tailnet HTTPS（--bg 后台持久化）
   tailscale serve --bg --https=443 http://127.0.0.1:18766

   # 3) 查看分配到的域名，形如 https://my-pc.tailxxxx.ts.net
   tailscale serve status
   ```
4. 生成配对二维码并扫码：
   ```bash
   ./agy-bridge pair -public-url https://my-pc.tailxxxx.ts.net
   ```
   > 注意：本项目只需要 `tailscale serve`（仅你自己的 Tailnet 设备可见），**不要**使用 `--funnel`（会把入口暴露到公网）。更多排障细节见 [tailscale-serve.md](tailscale-serve.md)。

---

## 方式 3 · USB / ADB 反向代理

适合插着数据线联调，或手机在无 Wi-Fi 环境下临时使用。

### 手动两步（Win / macOS / Linux 通用）

```bash
# 1. 启动桥接
./agy-bridge serve -addr 127.0.0.1:18766

# 2. 建立 ADB 反向端口映射
adb reverse tcp:18766 tcp:18766

# 3. 另开终端生成配对二维码（默认地址就是 http://127.0.0.1:18766）
./agy-bridge pair
```

### Windows 一键联调脚本

如果你从源码构建，可以直接跑：

```powershell
powershell -ExecutionPolicy Bypass -File deploy\adb-dev.ps1
# 桥接已在运行、只做 reverse + 安装：
powershell -ExecutionPolicy Bypass -File deploy\adb-dev.ps1 -SkipBridge
```

---

## 方式 4 · 自建公网 VPS 隧道（frp + Caddy / Nginx）

适合不想依赖第三方组网工具、希望手机直接走 5G 连自己云服务器的进阶用户。所有配置模板都在 [`vps-tunnel/`](vps-tunnel/) 目录中：

- `vps-tunnel/frps.toml`：VPS 服务端配置（强绑 `proxyBindAddr = "127.0.0.1"`，公网打不开裸桥接端口）
- `vps-tunnel/frpc.toml`：本机客户端配置（已开启 TLS 加密与心跳保活）
- `vps-tunnel/Caddyfile`：VPS 端反代模板（使用官方标准指令，含 `flush_interval -1` 防流式缓冲）
- `vps-tunnel/nginx.conf`：VPS 端 Nginx 反代模板（有域名版，含 `proxy_buffering off` 与限流）
- `vps-tunnel/agy-nginx.conf`：VPS 端 Nginx 模板（无域名 IP + 高位端口 + 自签证书指纹锁定版）

### 子方案 4A：有域名（Caddy 或 Nginx，自动 HTTPS）

1. **VPS 端**：
   - 生成一段随机 token：`openssl rand -hex 24`。
   - 部署 `frps`，填入 `vps-tunnel/frps.toml` 中的 `auth.token`。
   - 部署 Caddy 或 Nginx（二选一），将模板里的 `agy.example.com` 换成解析到你 VPS 的域名。
   - **注意**：如果域名挂了 Cloudflare，**必须关闭橙云（仅 DNS 解析）**，否则 WebSocket/流式输出会被缓冲卡顿。
2. **电脑端**：
   - 复制 `vps-tunnel/frpc.toml` 为 `vps-tunnel/frpc.local.toml`（已在 `.gitignore` 中忽略）。
   - 填入你的 `serverAddr`（VPS IP 或域名）和一致的 `auth.token`。
   - 同时运行 `agy-bridge serve` 和 `frpc -c deploy/vps-tunnel/frpc.local.toml`。
3. **扫码配对**：
   ```bash
   ./agy-bridge pair -public-url https://agy.example.com
   ```

### 子方案 4B：无域名（IP + 高位端口 + TLS 证书指纹锁定）

适合只有公网 IP（或 NAT VPS 仅放通少量高位端口）的场景：

1. 在 VPS 上签发一张带 IP SAN 的 ECC P-256 自签证书：
   ```bash
   openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
     -nodes -keyout leaf.key -out fullchain.pem -days 3650 \
     -subj "/CN=agy-bridge" -addext "subjectAltName=IP:<你的公网IP>"
   ```
2. 计算叶子证书的 SHA-256 指纹：
   ```bash
   openssl x509 -in fullchain.pem -outform der | sha256sum
   ```
3. 使用 `vps-tunnel/agy-nginx.conf`（或 `Caddyfile` 末尾的 IP 端口段），将 `<LISTEN_PORT>` 替换为 VPS 放通的高位端口，重启反代与 `frps`。
4. 电脑端把公网地址和证书指纹一次性打进配对二维码：
   ```bash
   ./agy-bridge pair -public-url https://<公网IP>:<高位端口> -fp sha256:<上一步算出的64位hex>
   ```
   手机扫一次就会自动填入地址、配对码与证书指纹；后续每次连接都会逐字节校验叶子证书 SHA-256，不匹配直接拒连，绝不跳过证书验证。

---

## 后台常驻与开机自启

### Windows（仓库内置守护脚本）

把 `agy-bridge.exe` 放到 `bridge/agy-bridge.exe`（若用 frp，再把 `frpc.exe` 和 `frpc.local.toml` 放到 `deploy/vps-tunnel/`），然后执行：

```powershell
# 注册登录自启计划任务并立即在后台静默运行（崩溃 5 秒自动拉起）
powershell -NoProfile -ExecutionPolicy Bypass -File deploy\windows-daemon\install-autostart.ps1

# 查看只读状态与最近日志
powershell -NoProfile -ExecutionPolicy Bypass -File deploy\windows-daemon\status.ps1

# 卸载开机自启
powershell -NoProfile -ExecutionPolicy Bypass -File deploy\windows-daemon\uninstall-autostart.ps1
```

### Linux（systemd 用户服务参考）

创建 `~/.config/systemd/user/agy-bridge.service`：

```ini
[Unit]
Description=AGY Android Host Bridge
After=network-online.target

[Service]
ExecStart=/usr/local/bin/agy-bridge serve -addr 127.0.0.1:18766 -state %h/.local/share/agy-bridge
Restart=always
RestartSec=5

[Install]
WantedBy=default.target
```

启用并启动：`systemctl --user enable --now agy-bridge`。

### macOS（launchd 参考）

可使用 `~/Library/LaunchAgents/io.github.theearlywinter.agy-bridge.plist` 配置 `RunAtLoad` 与 `KeepAlive`，指向 `/usr/local/bin/agy-bridge serve -addr 127.0.0.1:18766 -state /Users/<you>/.agy-bridge`。

---

## 设备管理与常见排障

```bash
# 查看已配对设备
./agy-bridge devices

# 吊销单个设备或全部设备（手机丢了可立刻踢下线）
./agy-bridge revoke <deviceId>
./agy-bridge revoke --all

# 全项自检（端口、状态目录、agy 路径、可选公网连通与证书指纹）
./agy-bridge doctor
```

| 现象 | 排查方向 |
|---|---|
| 启动报找不到 `agy` / `agy.exe` | 确认电脑已安装 Antigravity，或通过 `-exe <完整路径>` / 环境变量 `AGY_EXE` 指定 |
| 局域网手机连不上 | 确认启动时传了 `-addr 0.0.0.0:18766`（默认只绑 `127.0.0.1`），并检查电脑防火墙是否放行 `18766` |
| 手机提示 `401` | 请求已到达桥接但鉴权未通过：检查电脑和手机系统时间差是否超过 1 分钟，或设备已被 `revoke` 需重新配对 |
| 公网流式输出一坨一坨卡顿 | 检查 Nginx `proxy_buffering off` / Caddy `flush_interval -1`，以及是否误开了 Cloudflare 橙云代理 |
| TLS 指纹不匹配 | VPS 换证书后需重新计算 `openssl x509 ... \| sha256sum` 并在手机「设置 → 线路」中更新指纹 |
