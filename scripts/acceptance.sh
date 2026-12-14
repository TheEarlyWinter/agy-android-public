#!/usr/bin/env bash
# 强制验收清单里能自动化的部分（含 Go 测试、Compose 单测与 APK 检查）。跑法：
#   bash scripts/acceptance.sh
# 需要已经在项目根、能 source scripts/env.sh。
# 输出每条 PASS / FAIL（工具缺失计 FAIL 并注明未执行），最后给汇总；
# 不修改任何东西（只读 + 构建缓存）。
#
# v1.2.0（九期）：旧版 mygo 的 android/ 已退场。门禁范围 = shared + bridge 两个
# Go 模块 + android-compose 这一个 Compose 应用；下面每一节都只查这三处。
# v1.3.0（十期）：新增第 12 节，钉住十期的归档件（规范 / 视觉标杆）与 4 帧伴侣
# 头像 WebP 的身份（SHA-256 与体积），防止施工件被悄悄替换却没人发现。
# v1.3.1（十一期）：版本期望升到 1310 / 1.3.1；新增第 13 节，钉住 transcript
# 权威读通道（归档规范、transcript_reader、亚秒 cadence 常量、TimelineVersionTranscript、
# history_sync 带版本位、规范点名的单测与 Benchmark），防止读通道被退回全量重放。
# v1.4.0（十二期）：CLI 数据源退场（source=cli -> 400 bad_source），第 1 节
# 新增静态门禁：SourceCLI / antigravity-cli 在正式码与测试码里必须 0 命中，防止 CLI
# 双源被悄悄加回来。
# v1.4.1：APK 期望升到 1410 / 1.4.1、agy-bridge 版本常量同步到 1.4.1
# （桥接与 APK 必须同版本换）。
# v1.6.0：APK 期望升到 1600 / 1.6.0、agy-bridge 版本常量同步到 1.6.0。

set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
source scripts/env.sh

pass=0; fail=0
ok()   { printf '  \033[32mPASS\033[0m %s\n' "$1"; pass=$((pass+1)); }
bad()  { printf '  \033[31mFAIL\033[0m %s\n' "$1"; fail=$((fail+1)); }
section() { printf '\n\033[1m%s\033[0m\n' "$1"; }

GO_SRC="bridge shared"
KT_SRC="android-compose/app/src/main"
# 正式码 + 测试码（Compose 单测也要扫，别只盯 src/main）。
KT_ALL="android-compose/app/src/main android-compose/app/src/test"

section "1. 合规静态核查（bridge / shared / android-compose）"
hits=$({ grep -rniE "oauth_creds|antigravity-oauth-token" --include="*.go" $GO_SRC 2>/dev/null; \
         grep -rniE "oauth" --include="*.kt" --include="*.xml" "$KT_SRC" 2>/dev/null; } \
       | grep -viE "^[^:]+:[0-9]+:\s*(//|\*|<!--)" | grep -viE "严禁|绝不|红线|never|must not" | wc -l)
[ "$hits" -eq 0 ] && ok "0 处读取 OAuth 凭据" || bad "OAuth 关键词命中 $hits 处"

dbhits=$(grep -rniE '\.db"|sqlite3?\.Open|database/sql' --include="*.go" $GO_SRC 2>/dev/null \
         | grep -viE "^\S+:[0-9]+:\s*//" | wc -l)
[ "$dbhits" -eq 0 ] && ok "0 处读写官方 .db / SQLite" || bad ".db 相关代码 $dbhits 处"

cihits=$(grep -rn "clientInfo" --include="*.go" $GO_SRC 2>/dev/null | grep -v "_test.go" | grep -viE "^[^:]+:[0-9]+:\s*//" | wc -l)
[ "$cihits" -eq 0 ] && ok "ACP initialize 不传 clientInfo" || bad "clientInfo 出现 $cihits 处"

# v1.4.0（十二期）：CLI 数据源已退场，source=cli 现在直接被拒（400 bad_source）。
# 正式码与测试码里都不许再出现 SourceCLI / antigravity-cli —— 出现就说明有人把
# 双源又加回来了。*.md 历史归档不算（--include 已经排除）。
clihits=$(grep -rnE "SourceCLI|antigravity-cli" --include="*.go" --include="*.kt" $GO_SRC $KT_ALL 2>/dev/null | wc -l)
if [ "$clihits" -eq 0 ]; then
  ok "0 处残留 CLI 数据源（SourceCLI / antigravity-cli，含测试码）"
else
  bad "代码里残留 CLI 数据源 $clihits 处（source=cli 已退场，不该再出现）"
  grep -rnE "SourceCLI|antigravity-cli" --include="*.go" --include="*.kt" $GO_SRC $KT_ALL 2>/dev/null | head -10
fi

switchhits=$(grep -rniE "switch.?account|多账号|account.?pool|切号" --include="*.go" --include="*.kt" $GO_SRC "$KT_SRC" 2>/dev/null \
             | grep -viE "^\S+:[0-9]+:\s*(//|\*)" | wc -l)
[ "$switchhits" -eq 0 ] && ok "无切号 / 账号池入口" || bad "切号相关 $switchhits 处"

nonGemini=$(grep -rniE "claude|openai|gpt-4|anthropic" --include="*.go" bridge/internal shared 2>/dev/null \
            | grep -v "_test.go" | grep -viE "^\S+:[0-9]+:\s*//|filter|过滤|reject|never|不含" | wc -l)
[ "$nonGemini" -eq 0 ] && ok "非 Gemini 模型无暴露路径（测试夹具除外）" || bad "非 Gemini 引用 $nonGemini 处"

section "2. 自动化测试（shared + bridge + Compose）"
out=$(go test ./shared/... ./bridge/... -count=1 2>&1)
if [ $? -eq 0 ]; then
  ok "go test ./shared/... ./bridge/... 全绿（$(echo "$out" | grep -c '^ok') 个包）"
else
  bad "Go 测试失败"; echo "$out" | tail -20
fi
compose_out=""
if [ -x android-compose/gradlew ]; then
  compose_out=$(cd android-compose && ./gradlew testReleaseUnitTest --console=plain 2>&1)
elif [ -f android-compose/gradlew.bat ] && command -v cmd.exe >/dev/null 2>&1; then
  compose_out=$(cd android-compose && cmd.exe //c gradlew.bat testReleaseUnitTest --console=plain 2>&1)
fi
if [ -z "$compose_out" ]; then
  bad "Compose 单测未执行：找不到可用的 gradlew"
elif echo "$compose_out" | grep -q "BUILD SUCCESSFUL"; then
  ok "android-compose: testReleaseUnitTest 通过（含 StaticGateTest 与 v1.3.0 新单测）"
else
  bad "android-compose: testReleaseUnitTest 失败"; echo "$compose_out" | tail -30
fi

section "3. 安全鉴权（401 / 重放 / 限流）"
out=$(cd bridge && go test ./internal/auth/... ./internal/server/... -run 'Replay|Tamper|Expire|Rate|401|Unauthorized|Revoke' -count=1 -v 2>&1)
if [ $? -eq 0 ]; then
  n=$(echo "$out" | grep -c '^--- PASS')
  ok "鉴权用例 $n 条通过（未签名/篡改/过期/重放/限流/吊销）"
else
  bad "鉴权用例失败"; echo "$out" | tail -20
fi

section "4. Gemini 过滤"
out=$(cd bridge && go test ./internal/acp/... -run 'Gemini|Model|Filter' -count=1 -v 2>&1)
[ $? -eq 0 ] && ok "ACP 模型白名单用例通过" || { bad "Gemini 过滤用例失败"; echo "$out" | tail -10; }

section "5. 监控指标与真实 transcript"
out=$(cd bridge && go test ./internal/monitor/... -run 'Transcript|Real|Cache' -count=1 -v 2>&1)
[ $? -eq 0 ] && ok "监控用例通过（含真实 transcript 对齐）" || { bad "监控用例失败"; echo "$out" | tail -10; }

section "6. 画廊与 HTML 沙箱（Compose）"
drawer="android-compose/app/src/main/java/com/example/agyandroid/compose/ui/Drawer.kt"
sandbox="android-compose/app/src/main/java/com/example/agyandroid/compose/ui/HtmlSandbox.kt"
grep -q "allowFileAccess = false" "$drawer" && ok "WebView allowFileAccess = false" || bad "allowFileAccess 未关闭"
grep -q "allowContentAccess = false" "$drawer" && ok "WebView allowContentAccess = false" || bad "allowContentAccess 未关闭"
grep -q "domStorageEnabled = false" "$drawer" && ok "WebView domStorageEnabled = false" || bad "domStorageEnabled 未关闭"
grep -q "override fun shouldOverrideUrlLoading" "$drawer" && ok "shouldOverrideUrlLoading 已接管" || bad "缺少 shouldOverrideUrlLoading"
grep -q "onReceivedSslError" "$drawer" && grep -q "handler?.cancel()" "$drawer" \
  && ok "onReceivedSslError 一律 cancel()" || bad "SSL 错误未拒绝"
grep -q "addJavascriptInterface" "$drawer" && bad "WebView 挂了 JS 桥" || ok "无 addJavascriptInterface"
grep -q 'SANDBOX_HOST = "agy-artifact.invalid"' "$sandbox" \
  && ok "相对资源走虚拟域 agy-artifact.invalid 隔离" || bad "缺少虚拟域隔离"
if grep -q "fun resolveSandboxRelativePath" "$sandbox" \
   && grep -q '"\." ->' "$sandbox" && grep -q '"\.\." ->' "$sandbox" \
   && grep -q "HIDDEN_SEGMENTS" "$sandbox"; then
  ok "相对路径解析含 .. 逃逸与隐藏目录拦截"
else
  bad "缺少 .. 逃逸 / 隐藏目录拦截"
fi
grep -q "shouldInterceptRequest" "$drawer" && ok "子资源经 shouldInterceptRequest 签名拉取" || bad "缺少子资源拦截"

section "7. 主题色板与极简门禁（Compose）"
theme="android-compose/app/src/main/java/com/example/agyandroid/compose/ui/Theme.kt"
grep -q "FAF7F2" "$theme" && ok "奶霜日间 #FAF7F2" || bad "缺少奶霜日间色板"
grep -q "1C1829" "$theme" && ok "奶霜夜间 #1C1829" || bad "缺少奶霜夜间色板"
grep -q "F4F4F6" "$theme" && ok "极简白 #F4F4F6" || bad "缺少极简白色板"
grep -q "0F0F12" "$theme" && ok "极简黑 #0F0F12" || bad "缺少极简黑色板"
grep -q "val catEars: Boolean = false" android-compose/app/src/main/java/com/example/agyandroid/compose/data/Prefs.kt \
  && ok "猫耳默认关闭" || bad "猫耳不是默认关"
grep -q "class StaticGateTest" android-compose/app/src/test/java/com/example/agyandroid/compose/StaticGateTest.kt \
  && ok "StaticGateTest 存在（零禁词/零 Emoji/零符号图标/零 OAuth/零 .db）" || bad "缺少 StaticGateTest"

section "8. Compose APK 身份、签名与 16 KB 页对齐"
apk="${COMPOSE_APK:-${APK:-}}"
if [ -z "$apk" ]; then
  apk=$(ls -t android-compose/app/build/outputs/apk/release/agy-android-public-*.apk android-compose/app/build/outputs/apk/release/agy-android-compose-*.apk android-compose/app/build/outputs/apk/release/app-release.apk 2>/dev/null | head -1)
fi
if [ -z "$apk" ] || [ ! -f "$apk" ]; then
  bad "没找到 Compose APK（COMPOSE_APK=$apk）；先跑 agyComposeReleaseApk"
else
  size=$(du -h "$apk" | cut -f1)
  bt_dir=$(ls -d "$ANDROID_HOME"/build-tools/*/ 2>/dev/null | sort -V | tail -1)
  za=""
  for cand in "$bt_dir/zipalign" "$bt_dir/zipalign.exe"; do
    [ -n "$cand" ] && [ -x "$cand" ] && za="$cand"
  done
  if [ -z "$za" ]; then
    bad "zipalign 未执行：$ANDROID_HOME/build-tools 下找不到（工具缺失）"
  elif "$za" -c -P 16 -v 4 "$apk" >/dev/null 2>&1; then
    ok "APK $apk（$size）16 KB 页对齐通过"
  else
    bad "zipalign -P 16 校验失败：$apk"
  fi
  aapt2=""
  for cand in "$bt_dir/aapt2" "$bt_dir/aapt2.exe"; do
    [ -n "$cand" ] && [ -x "$cand" ] && aapt2="$cand"
  done
  if [ -z "$aapt2" ]; then
    bad "包名校验未执行：找不到 aapt2"
  else
    badging=$("$aapt2" dump badging "$apk" 2>/dev/null | head -1)
    case "$badging" in
      *"name='io.github.theearlywinter.agyandroid'"*) ok "包名 io.github.theearlywinter.agyandroid" ;;
      *) bad "包名不符，疑似装错 APK：$badging" ;;
    esac
    case "$badging" in
      *"versionCode='1600'"*"versionName='1.6.0'"*) ok "版本 versionCode 1600 / versionName 1.6.0" ;;
      *) bad "版本不符（期望 1600 / 1.6.0）：$badging" ;;
    esac
    # 签名状态（v1.2.0 修）：Git Bash 里直接调用 apksigner(.bat)，不再套
    # cmd.exe //c "$(cygpath ...)"——那层嵌套双引号会被 Windows 拆坏，报
    # "The syntax of the command is incorrect."，把已签名包误判成未签名。
    apksigner=""
    for cand in "$bt_dir/apksigner" "$bt_dir/apksigner.exe" "$bt_dir/apksigner.bat"; do
      [ -n "$cand" ] && [ -e "$cand" ] && apksigner="$cand"
    done
    if [ -n "$apksigner" ]; then
      sig_out=$("$apksigner" verify --print-certs "$apk" 2>&1 | head -4)
      # apksigner 对未签名包退出码非 0 且不打印 DN；对已签名包打印证书链。
      dn=$(echo "$sig_out" | grep -iE "certificate DN|Signer #1 certificate DN" | head -1)
      if [ -n "$dn" ]; then
        ok "APK 已签名（v2 及以上）：$dn"
      elif echo "$sig_out" | grep -qi "does not verify\|DOES NOT VERIFY"; then
        bad "apksigner 验签失败：$(echo "$sig_out" | head -1)"
      else
        bad "APK 未签名（覆盖安装前必须签名）：$(echo "$sig_out" | head -1)"
      fi
    else
      bad "签名状态未执行：找不到 apksigner"
    fi
  fi
  if command -v sha256sum >/dev/null 2>&1; then
    ok "APK SHA-256：$(sha256sum "$apk" | cut -d' ' -f1)"
  elif command -v shasum >/dev/null 2>&1; then
    ok "APK SHA-256：$(shasum -a 256 "$apk" | cut -d' ' -f1)"
  else
    bad "SHA-256 未执行：找不到 sha256sum/shasum"
  fi
  readelf=""
  for cand in "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-readelf "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-readelf.exe; do
    [ -x "$cand" ] && readelf="$cand"
  done
  tmp=$(mktemp -d)
  unzip -o -q "$apk" 'lib/*/*.so' -d "$tmp" 2>/dev/null
  so_count=$(find "$tmp" -name "*.so" 2>/dev/null | wc -l)
  if [ "$so_count" -eq 0 ]; then
    if unzip -l "$apk" 2>/dev/null | grep -q "AndroidManifest.xml" && unzip -l "$apk" 2>/dev/null | grep -qE "classes[0-9]*\.dex"; then
      ok "无原生库：16 KB LOAD 检查不适用；包结构（含 Manifest 与 dex）完整"
    else
      bad "无原生库且包结构不完整（缺 AndroidManifest.xml 或 dex）"
    fi
  elif [ -z "$readelf" ]; then
    bad "原生库对齐未执行：找不到 llvm-readelf（APK 含 $so_count 个 .so）"
  else
    checked=0; misaligned=""
    for so in $(find "$tmp" -name "*.so" 2>/dev/null); do
      checked=$((checked+1))
      loads=$("$readelf" -l "$so" 2>/dev/null | awk '/LOAD/{print $NF}')
      if [ -z "$loads" ]; then
        misaligned="$misaligned $(basename "$so")[readelf 无输出]"
        continue
      fi
      bad_align=$(echo "$loads" | grep -v '^0x4000$' | head -3 | tr '\n' ' ')
      if [ -n "$bad_align" ]; then
        misaligned="$misaligned $(basename "$so")[$bad_align]"
      fi
    done
    if [ -n "$misaligned" ]; then
      bad "原生库 LOAD 对齐不合格：$misaligned"
    else
      ok "全部 $checked 个原生库 LOAD 段均 0x4000（16 KB）对齐"
    fi
  fi
  rm -rf "$tmp"
fi

section "9. 四路模板"
grep -q "proxy_buffering off" deploy/vps-tunnel/nginx.conf && ok "Nginx: proxy_buffering off" || bad "Nginx 缺 proxy_buffering off"
grep -q "flush_interval -1" deploy/vps-tunnel/Caddyfile && ok "Caddy: flush_interval -1" || bad "Caddy 缺 flush_interval -1"
grep -q 'proxyBindAddr = "127.0.0.1"' deploy/vps-tunnel/frps.toml && ok "frps 只绑 127.0.0.1" || bad "frps 绑定不对"
grep -q "adb reverse" deploy/adb-dev.ps1 && ok "ADB 脚本含 reverse" || bad "ADB 脚本缺 reverse"
grep -q "tailscale serve" deploy/tailscale-serve.md && ok "Tailscale Serve 模板存在" || bad "缺 Tailscale 模板"

section "10. 端口 18766 / Caddy 标准指令 / 指纹 / 二维码"
grep -q 'DefaultAddr = "127.0.0.1:18766"' bridge/internal/server/server.go \
  && ok "bridge 默认 127.0.0.1:18766" || bad "bridge 默认端口不是 18766"
grep -q 'DEFAULT_ADB = "http://127.0.0.1:18766"' android-compose/app/src/main/java/com/example/agyandroid/compose/data/Route.kt \
  && ok "Compose 默认 ADB 18766" || bad "Compose 默认 ADB 不是 18766"
if grep -vE '^[[:space:]]*#' deploy/vps-tunnel/Caddyfile | grep -q "rate_limit"; then
  bad "Caddyfile 里还有 caddy-ratelimit 插件的 rate_limit（官方 Caddy 起不来）"
else
  ok "Caddyfile 不含插件指令"
fi
grep -q "object PinnedClients" android-compose/app/src/main/java/com/example/agyandroid/compose/data/TlsPinning.kt \
  && ok "TLS 指纹锁定走 PinnedClients" || bad "缺少 PinnedClients 指纹锁定"
grep -rq "qrterm" bridge/cmd/agy-bridge/main.go && ok "pair 走 qrterm 渲染二维码" || bad "pair 没有二维码"

section "11. 极简 UI（单路由 / 矢量图标 / CameraX 扫码）"
main_kt="android-compose/app/src/main/java/com/example/agyandroid/compose/MainActivity.kt"
grep -q "screens.lastOrNull()" "$main_kt" && ok "单路由栈（screens.lastOrNull）" || bad "找不到单路由栈"
grep -q "strokeIcon(" android-compose/app/src/main/java/com/example/agyandroid/compose/ui/Icons.kt \
  && ok "图标走纯矢量 strokeIcon" || bad "图标没有走矢量绘制"
grep -q "ProcessCameraProvider" android-compose/app/src/main/java/com/example/agyandroid/compose/ui/ScanScreen.kt \
  && ok "扫码接入 CameraX" || bad "没有接入 CameraX"
grep -q "unbindAll()" android-compose/app/src/main/java/com/example/agyandroid/compose/ui/ScanScreen.kt \
  && ok "离页解绑相机（unbindAll）" || bad "没有释放相机"
grep -q "class StaticGateTest" android-compose/app/src/test/java/com/example/agyandroid/compose/StaticGateTest.kt \
  && ok "极简/合规静态门禁测试存在" || bad "缺少静态门禁测试"

section "12. 开源许可、敏感文件隔离、4 帧默认头像与 2A 判忙件"
if [ -f LICENSE ] && grep -q "MIT License" LICENSE; then
  ok "开源协议 LICENSE（MIT）存在"
else
  bad "缺少 MIT LICENSE 文件"
fi
secret_tracked=0
if [ -d .git ]; then
  secret_tracked=$(git ls-files | grep -iE '\.(jks|keystore|pem|key|crt|local\.)|keystore\.properties$|local\.properties$|device_secret|pairing-token' | wc -l)
fi
if [ "$secret_tracked" -eq 0 ]; then
  ok "Git 跟踪清单零密钥 / 零本地凭据文件"
else
  bad "Git 跟踪清单混入敏感文件 $secret_tracked 个"
fi
avatar_ok=1
for frame in idle blink thinking alert; do
  f="android-compose/app/src/main/res/drawable-nodpi/avatar_companion_${frame}.webp"
  if [ ! -f "$f" ]; then
    bad "缺少伴侣头像帧 $frame"
    avatar_ok=0
  else
    sz=$(wc -c < "$f" | tr -d ' ')
    if [ "$sz" -gt 40960 ]; then
      bad "头像帧 $frame 超 40 KB（$sz 字节）"
      avatar_ok=0
    fi
  fi
done
[ "$avatar_ok" -eq 1 ] && ok "4 帧伴侣头像 WebP 齐全且单张 ≤40 KB"
grep -q 'const version = "1.6.0"' bridge/cmd/agy-bridge/main.go \
  && ok "agy-bridge 版本常量 1.6.0" || bad "agy-bridge 版本常量不是 1.6.0"
grep -q 'GET /api/v1/activity' bridge/internal/server/server.go \
  && ok "GET /api/v1/activity 已注册（走 authenticated）" || bad "缺少 activity 路由"
[ -f bridge/internal/acp/busy.go ] && grep -q "func InspectTranscriptBusy" bridge/internal/acp/busy.go \
  && ok "2A 结构化判忙 InspectTranscriptBusy 存在" || bad "缺少 2A 判忙模块"
grep -q "desktop_busy_queued" shared/protocol/protocol.go \
  && grep -q "desktop_queue_cleared" shared/protocol/protocol.go \
  && grep -q "cancel_queued" shared/protocol/protocol.go \
  && ok "2A 三个帧类型已写进协议" || bad "2A 帧类型缺失"

section "13. transcript 权威读通道与亚秒同步"
# 读通道本体：文件 + 三个承重点（优先 transcript_full、增量 refresh、按 rev 增量 syncDelta）。
[ -f bridge/internal/acp/transcript_reader.go ] \
  && ok "bridge/internal/acp/transcript_reader.go 存在" || bad "缺少 transcript_reader.go"
grep -q "transcript_full.jsonl" bridge/internal/acp/transcript_reader.go \
  && ok "读通道优先 transcript_full.jsonl（未截断正文）" || bad "读通道没有优先 transcript_full.jsonl"
grep -qE "func \(r \*transcriptReader\) refresh\(\)" bridge/internal/acp/transcript_reader.go \
  && ok "增量 refresh() 存在（offset 推进 / 半行不推进）" || bad "缺少 refresh() 增量入口"
grep -qE "func \(r \*transcriptReader\) syncDelta\(" bridge/internal/acp/transcript_reader.go \
  && ok "syncDelta() 按 Rev 增量下发存在" || bad "缺少 syncDelta()"

# 亚秒节奏四个常量：必须是具体数值，不能被改回 2s 级轮询还能过门禁。
for cad in "syncPoll:[[:space:]]+250 \* time\.Millisecond" "syncDebounce:[[:space:]]+200 \* time\.Millisecond" \
           "syncMaxDelay:[[:space:]]+1000 \* time\.Millisecond" "scanInterval:[[:space:]]+2 \* time\.Second"; do
  if grep -qE "$cad" bridge/internal/server/server.go; then
    ok "cadence 常量在位：$cad"
  else
    bad "cadence 常量缺失或被改：$cad"
  fi
done

# 协议版本位：TimelineVersionTranscript 必须是 2，且 history_sync 帧构造真的带上它。
grep -q "TimelineVersionTranscript = 2" shared/protocol/protocol.go \
  && ok "protocol: TimelineVersionTranscript = 2" || bad "protocol 缺 TimelineVersionTranscript = 2"
grep -q "TimelineVersion .*json:\"timeline_version,omitempty\"" shared/protocol/protocol.go \
  && ok "protocol: history_sync 带 timeline_version 线字段" || bad "history_sync 缺 timeline_version 字段"
grep -q "f.TimelineVersion = s.cfg.Engine.TimelineVersion(src, cid)" bridge/internal/server/ws.go \
  && ok "history_sync 帧构造真的写入 TimelineVersion" || bad "history_sync 帧没有写 TimelineVersion"

# 规范点名的单测与 Benchmark：名字必须还在，防止把门禁测试删掉/改名。
tests_missed=""
for t in TestTranscriptReaderFullPipeline TestTranscriptReaderIncrementalAndPartialLine \
         TestTranscriptReaderPrefersFullOverCompact TestTranscriptReaderErrorRecord \
         TestTranscriptReaderCacheBounded BenchmarkTranscriptReaderCold2000Lines \
         BenchmarkTranscriptReaderIncrementalAppend; do
  grep -qE "^func $t\([tb] \*testing\.[TB]\)" bridge/internal/acp/transcript_reader_test.go || tests_missed="$tests_missed $t"
done
[ -z "$tests_missed" ] \
  && ok "transcript_reader_test.go 含规范点名的 5 个单测 + 2 个 Benchmark" \
  || bad "缺少规范点名的测试：$tests_missed"
grep -q "func TestWsSubSecondTranscriptSync(" bridge/internal/server/transcript_sync_test.go \
  && ok "TestWsSubSecondTranscriptSync 存在（真 Manager 亚秒端到端）" || bad "缺少 TestWsSubSecondTranscriptSync"
grep -q "func TestCloseWorkerFailureNeverPoisonsSyncedSig(" bridge/internal/acp/transcript_reader_test.go \
  && ok "TestCloseWorkerFailureNeverPoisonsSyncedSig 存在（回退不污染 syncedSig）" || bad "缺少回退不污染测试"

# 返工契约（v1.3.1 审计整改）：截断/重写要通知手机、VIEW_FILE 不能再丢、帧里带 stale_baseline。
grep -q 'json:"stale_baseline,omitempty"' shared/protocol/protocol.go \
  && ok "protocol: ServerFrame 带 stale_baseline 线字段（纯追加）" || bad "protocol 缺 stale_baseline"
grep -q 'StaleBaseline bool `json:"stale_baseline,omitempty"`' shared/protocol/protocol.go \
  && ok "protocol: stale_baseline 是 bool 字段" || bad "stale_baseline 字段类型不对"
grep -q 'staleBaseline: Boolean = false' android-compose/app/src/main/java/com/example/agyandroid/compose/data/Protocol.kt \
  && ok "Kotlin: ServerFrame 解析 stale_baseline" || bad "Kotlin 未解析 stale_baseline"
grep -q 'if (staleBaseline)' android-compose/app/src/main/java/com/example/agyandroid/compose/data/TimelineSync.kt \
  && ok "Kotlin: planHistorySync 在 staleBaseline 时走 QuietRebuild（优先于 inPlaceOnly）" \
  || bad "planHistorySync 未处理 staleBaseline"
grep -q 'staleBaseline = frame.staleBaseline' android-compose/app/src/main/java/com/example/agyandroid/compose/data/AppController.kt \
  && ok "Kotlin: onHistorySyncFrame 把帧里的 stale_baseline 传给决策" || bad "AppController 没传 staleBaseline"
grep -q '"GENERIC", "VIEW_FILE", "LIST_DIRECTORY"' bridge/internal/acp/transcript_reader.go \
  && ok "读通道: VIEW_FILE / LIST_DIRECTORY 按 GENERIC 处理（工具卡不再永久 running）" \
  || bad "读通道丢弃 VIEW_FILE / LIST_DIRECTORY"
grep -q '"CONVERSATION_HISTORY"' bridge/internal/acp/transcript_reader.go \
  && ok "读通道: CONVERSATION_HISTORY 明确忽略（无 content 的簿记行）" || bad "缺少 CONVERSATION_HISTORY 分支"
grep -q 'func cloneMessage(' bridge/internal/acp/transcript_reader.go \
  && ok "读通道: 出帧深拷 Tool/Diff/Images（出帧与就地更新不共享指针）" || bad "缺少 cloneMessage 深拷"
grep -q 'func (r \*transcriptReader) trimPendingLocked' bridge/internal/acp/transcript_reader.go \
  && ok "读通道: pending 裁剪按未完成槽计数（不丢还在跑的槽）" || bad "pending 裁剪逻辑未修"
rework_missed=""
for t in TestTranscriptStaleBaselineOnFileRewrite TestRefreshReportsStaleBaselineOnRewrite \
         TestTranscriptViewAndListRowsSettleTheirCard TestTranscriptDeltaDetachedFromInPlaceUpdates \
         TestTranscriptPendingTrimKeepsOpenSlot TestReconcileAfterTurnWaitsForTheLateFlush \
         TestLiveAndHistoryNumberingAgree; do
  grep -qE "^func $t\(t \*testing.T\)" bridge/internal/acp/rework_test.go || rework_missed="$rework_missed $t"
done
[ -z "$rework_missed" ] \
  && ok "返工用例齐备（stale_baseline / VIEW_FILE / 深拷 / pending / reconcile / 两套编号一致）" \
  || bad "缺少返工用例：$rework_missed"
grep -q "^func TestHistorySyncFrameCarriesStaleBaseline(" bridge/internal/server/ws_sync_test.go \
  && ok "server: 帧与线格式带 stale_baseline 的断言存在" || bad "缺少 stale_baseline 帧断言"
grep -q "m.reconcileAfterTurn(s, len(prefix)+len(msgs), len(msgs), hasTranscript)" bridge/internal/acp/manager.go \
  && ok "manager: reconcile 完整性判据按「此前快照 + 本回合条数」计算" || bad "reconcile 判据未修"

printf '\n\033[1m汇总：%d PASS / %d FAIL\033[0m\n' "$pass" "$fail"
[ "$fail" -eq 0 ]
