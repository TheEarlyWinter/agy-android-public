# AGY Android

用手机遥控你自己电脑上的 Antigravity（`agy`）桌面端 Agent：随手问、续对话、审工具调用、答提问卡、传图片附件、调电脑技能、生成长图或导出完整会话。

客户端基于原生 **Kotlin + Jetpack Compose**（`android-compose/`，包名 `io.github.theearlywinter.agyandroid`），宿主机桥接服务基于轻量跨平台 **Go**（`bridge/`，支持 Windows / macOS / Linux），支持局域网、Tailscale、USB/ADB 及公网 VPS 隧道四种接入方式。

![version](https://img.shields.io/badge/version-1.6.0-blue)
![android](https://img.shields.io/badge/Android-9.0%2B%20(API%2028)-brightgreen)
![compose](https://img.shields.io/badge/UI-Jetpack%20Compose-blueviolet)
![license](https://img.shields.io/badge/license-MIT-green)

<p align="center">
  <img src="docs/assets/brand-preview-v160.png" width="760" alt="AGY Android 开源版应用图标与四帧默认伴侣头像预览">
</p>

---

## 核心功能（v1.6.0）

- **三栏伴侣主屏 & 随手问**
  - 冷启直达 `对话 / 今日 / 监控` 三栏主屏；默认「每次空白随手问」，也可在设置中切换「专属常驻主对话」或「续聊上次会话」，顶栏支持一键「新话题」。
  - 居中 4 帧状态动态头像（`待机 / 眨眼 / 思考中 / 待审批提醒`）；支持将**首页大头照**与**对话头像**分开自定义（兼容静图、GIF、Animated WebP）。
  - 内置 4 套主题：极简白、极简黑、奶霜日间、奶霜夜间（默认跟随系统）。
- **亚秒级同步 & 桌面协同**
  - 读路径直连桌面端 `transcript_full.jsonl` / `transcript.jsonl` 增量同步，写路径走官方 `agy acp` 协议，桌面端和手机端对话实时对齐。
  - **2A 桌面判忙排队**：电脑端正在跑任务时，手机发送的新消息自动进入排队，待桌面空闲自动无缝投递，不打断电脑端当前执行。
  - **原生提问卡 & 通知栏快捷审批**：支持多题单选/多选与自定义回答；工具权限审批在「今日」收件箱置顶，也支持直接在系统通知栏点击「允许 / 拒绝」。
- **原生富文本、LaTeX 与产物预览**
  - 原生 Markdown 排版、代码块一键复制、宽表格横向滑动与原生 LaTeX 公式渲染。
  - 附件上传、相机直拍、接收其他 App 系统分享的文件/图片；支持预览会话产物画廊，以及带相对资源沙箱隔离的 HTML 预览。
- **电脑端 Skills 同步**
  - 自动扫描宿主机已安装的技能（`.agents/skills`、`.agent/skills`、`.gemini/config/skills` 等），手机端支持搜索、收藏、最近使用，以轻量标签挂入当前输入，不污染聊天展示。
- **纯文本复制、长图卡片与会话导出**
  - 单条消息支持去格式纯文本复制；支持**原生 / 精美 / 极简**三种风格长图生成（自动分页防断行，支持保存到相册或系统分享）。
  - 支持整场或勾选多条消息导出为 `.md`、`.txt` 或离线单文件 `.html`（带公式、目录、亮暗切换与打印样式）。

---

## 实机截图

> 以下为 Android 实机截图（演示开启了「奶霜日间」主题、输入岛猫耳与自定义助手昵称；开源版默认助手名为 `AGY`，主题、昵称、首页大头照与对话头像均可在设置中自由切换）。

| 伴侣主屏 & 挂载电脑技能 | 原生 LaTeX 公式 & 思考折叠 | 工具调用 & 扩展菜单 |
|---|---|---|
| <img src="docs/screenshots/01-home-quick-ask.png" width="220" alt="伴侣主屏与电脑技能"> | <img src="docs/screenshots/02-chat-latex.png" width="220" alt="原生LaTeX公式渲染"> | <img src="docs/screenshots/03-chat-tools-menu.png" width="220" alt="工具调用与扩展菜单"> |

| 消息操作（纯文本 / 长图 / 导出） | 精美长图预览（支持分页与公式） | 设置页 & 双头像独立配置 |
|---|---|---|
| <img src="docs/screenshots/04-message-actions.png" width="220" alt="消息操作单"> | <img src="docs/screenshots/05-long-image-preview.png" width="220" alt="精美长图预览"> | <img src="docs/screenshots/06-settings-dual-avatar.png" width="220" alt="双头像独立设置"> |

---

## 5 分钟快速上手

> **懒人推荐（交给 AI Agent 自动部署）**：如果你电脑上正在用 Antigravity / Claude Code / Codex / Cursor 等 AI Agent，不用自己敲命令，直接把下面这句话发给它即可全自动完成环境检查、下载校验、打通线路与配对（完整 Agent 操作手册与安全红线见 [**`deploy/AGENT_DEPLOY.md`**](deploy/AGENT_DEPLOY.md)）：
>
> ```text
> 请阅读 https://github.com/TheEarlyWinter/agy-android-public/blob/main/deploy/AGENT_DEPLOY.md 并严格按其中的步骤与红线，帮我在这台电脑上部署 agy-bridge 并完成手机配对。
> ```

### 1. 下载预编译发行包（推荐）

直接前往 [Releases](https://github.com/TheEarlyWinter/agy-android-public/releases) 下载对应版本：

- **手机端**：安装 `agy-android-public-1.6.0.apk`（Android 9.0+ / arm64-v8a）
- **电脑端**：下载对应系统的 `agy-bridge` 单文件程序：
  - Windows：`agy-bridge-1.6.0-windows-amd64.exe`
  - macOS（Apple Silicon）：`agy-bridge-1.6.0-darwin-arm64`
  - macOS（Intel）：`agy-bridge-1.6.0-darwin-amd64`
  - Linux：`agy-bridge-1.6.0-linux-amd64`

> 前置条件：电脑上已安装并登录 Antigravity，且终端里可以运行 `agy`（如果未加入 `PATH`，启动桥接时用 `-exe <agy完整路径>` 指定即可）。

### 2. 启动桥接并扫码配对

以最常用的 **Tailscale 免费异地直连**（出门 5G 也能连，零服务器成本）或 **同 Wi-Fi 局域网直连**为例：

**方案 A：Tailscale（推荐，支持外网且自带 HTTPS）**
```bash
# 1. 启动桥接（仅监听本机回环，安全不裸奔）
./agy-bridge serve

# 2. 开启 Tailscale HTTPS 代理（电脑与手机登录同一 Tailscale 账号）
tailscale serve --bg --https=443 http://127.0.0.1:18766
tailscale serve status   # 复制输出的 https://<设备名>.tailxxxx.ts.net

# 3. 另开终端生成配对二维码（60 秒有效）
./agy-bridge pair -public-url https://<设备名>.tailxxxx.ts.net
```

**方案 B：同 Wi-Fi 局域网直连（仅限家庭等信任网络）**
```bash
# 1. 监听局域网接口
./agy-bridge serve -addr 0.0.0.0:18766

# 2. 另开终端生成配对二维码（把 IP 换成电脑的局域网 IP，如 192.168.1.5）
./agy-bridge pair -public-url http://192.168.1.5:18766
```

打开手机上的 **AGY** App → 进入 **设置与连接** → 点击 **扫码配对**，扫终端里的二维码即可完成绑定。

> 需要 **USB / ADB 直连**、**公网 VPS 自建隧道（frp + Caddy/Nginx/自签指纹锁定）** 或 **开机后台自启**？完整四合一教程见 [**`deploy/README.md`**](deploy/README.md)。

---

## 安全与合规边界

本项目定位为个人自托管的本地遥控工具，严格遵守以下边界：

- **仅调用未修改的官方 `agy acp`**：不伪造 `clientInfo`，不绕过或修改官方客户端。
- **零凭据窃取、零数据库入侵**：绝不读取任何 OAuth Token 文件，绝不读写官方 `.db` / SQLite 数据库；只读访问本地 `transcript*.jsonl` 与 `brain/<cid>/` 产物目录（经过 UUID 校验、路径清洗与真实路径沙箱检查）。
- **应用层强鉴权**：除 `/api/v1/health` 与 60 秒一次性配对窗口外，所有 HTTP/WS 请求均强制验证 `X-Device-Id` / `X-Timestamp` / `X-Nonce` / `X-Signature`（HMAC-SHA256 防篡改、防重放）；手机端密钥保存在 Android Keystore（AES-256-GCM）。
- **可选 TLS 指纹锁定**：使用自签证书时，手机端支持叶子证书 SHA-256 指纹逐字节校验（Pinning），绝不降级为跳过证书校验。

---

## 已知限制与注意事项

使用前请了解以下由架构、官方客户端机制及当前实现边界带来的限制：

- **需要电脑保持开机在线**：本项目为自托管直连架构，不经云端中转；电脑关机、休眠或断网时无法发起新对话（手机端仍可离线查看本地已缓存历史）。
- **电脑端 GUI 刷新存在滞后**：电脑端发言到手机端支持亚秒级实时同步；但手机端新建或续写的记录，因 Antigravity 桌面端 GUI 不会热重读外部 ACP 写入，**需重启一次电脑端 Antigravity 才能在桌面界面看到最新聊天记录**（历史数据本身已正常落盘）。
- **单源桌面端 & 仅 Gemini 模型**：仅对接官方桌面端数据源（`agy acp --app-data-dir antigravity`），不支持独立 CLI 模式，不支持多账号切换/账号池；模型选择器按白名单仅展示 Gemini 系列模型。
- **平台与架构范围**：
  - 手机端仅支持 **Android 9.0+（API 28）且 `arm64-v8a` 架构**，暂不支持 iOS 或 32 位旧设备。
  - 宿主机 `agy-bridge` 虽提供 Windows / macOS / Linux 四端预编译二进制，但目前仅 **Windows** 经过长期真机与实网全链路验证；macOS / Linux 为交叉编译产物，如遇路径或权限差异，请通过 `-exe` / `-gen-dir` 手动指定并反馈。
- **不含语音功能**：无语音输入（STT）与内置语音播报（TTS），不申请麦克风权限。
- **超时与大小硬上限**：
  - 电脑端忙碌时手机消息自动进入 2A 排队，单条独立等待上限 **30 分钟**（超时后自动退回草稿或待恢复区，不丢文字）。
  - 工具审批卡与原生提问卡单次挂起上限 **12 分钟**，超时自动取消。
  - 单条消息最多附带 **9 个附件**，单个文件上限 **15 MiB**；离线 HTML 导出内嵌图片总上限 **12 MiB**（超出部分显示占位提示）。
- **双端版本需同步升级**：手机 APK 与宿主机 `agy-bridge` 协议配套使用，升级大版本时请两端同时更新，避免混用旧桥接导致新接口不可用。
- **后台保活受系统策略限制**：Android 15+ 对 `dataSync` 前台服务有系统配额，部分国产 ROM 也会限制后台常驻；如需息屏及时收到审批通知，请在系统电池管理中为本应用开启「无限制 / 允许后台运行」。

---

## 架构概览

```text
Android App (android-compose, Kotlin + Jetpack Compose)
   │  HMAC-SHA256 签名 HTTPS + WebSocket（可选 TLS 叶子证书 Pinning）
   ▼
宿主机桥接 agy-bridge (bridge/, Go 跨平台单文件)
   ├─ 写路径与交互：官方 agy acp --app-data-dir antigravity --process-per-session
   ├─ 读路径：TranscriptReader 增量读取 transcript_full.jsonl / transcript.jsonl
   ├─ 产物与技能：只读扫描 brain/<cid>/ 与宿主机本地 Skills 目录
   └─ shared/：Go 与 Android 共享的协议帧与指标语义
```

| 目录 | 说明 |
|---|---|
| `android-compose/` | 原生 Kotlin + Jetpack Compose Android 客户端 |
| `bridge/` | 宿主机 Go 桥接守护服务（ACP 管理、HTTP/WS、2A 排队、鉴权、监控、技能） |
| `shared/` | 共享协议定义、签名算法与 transcript 指标计算 |
| `deploy/` | 四合一接入指南、Windows 自启守护脚本、VPS 隧道模板（frp / Caddy / Nginx） |
| `scripts/` | `env.sh` 便携工具链探测、`acceptance.sh` 全仓自动化验收门禁 |

---

## 从源码自行构建

环境要求：**Go 1.24+**、**JDK 17**、**Android SDK 36**。

```bash
# 1. 运行 Go 静态检查与测试
go vet ./shared/... ./bridge/...
go test -race -count=1 ./shared/... ./bridge/...

# 2. 编译宿主机 agy-bridge
cd bridge
go build -o agy-bridge ./cmd/agy-bridge

# 3. 运行 Android 单元测试并构建 Release APK
cd ../android-compose
./gradlew testDebugUnitTest testReleaseUnitTest agyComposeReleaseApk
```

若需要给 Release APK 签名，在 `android-compose/` 根目录创建 `keystore.properties`（已在 `.gitignore` 中忽略，切勿提交）：

```properties
storeFile=/absolute/path/to/your-release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

常用排障可直接运行宿主机体检命令：

```bash
./agy-bridge doctor
```

---

## 免责声明与开源协议

- 本项目为社区第三方开源客户端，与 Google 或 Antigravity 官方无任何从属、合作或背书关系。
- 本项目仅供个人在自有设备上合法自托管使用；请妥善保管配对设备与公网隧道配置，勿在不受信任的公共网络裸露明文监听端口。
- 本项目采用 [MIT License](LICENSE) 开源。
