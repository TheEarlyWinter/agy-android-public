# 线路 3 · Tailscale Serve（零公网端口）

`agy-bridge` 永远只听 `127.0.0.1:18766`。Tailscale Serve 在**本机**把它挂到 Tailnet 内部域名上，
不需要开防火墙、不需要域名备案、证书由 Tailscale 自动签发。

## 一次性准备

1. 在电脑和手机上分别安装并登录同一个 Tailscale 账号：

   ```powershell
   tailscale up
   tailscale status          # 看到本机名字，比如 my-pc
   ```

2. 确认 MagicDNS 名字能解析：

   ```powershell
   tailscale status --json | Select-String -Pattern '"DNSName"'
   # 形如 my-pc.tailxxxx.ts.net.
   ```

## 起 bridge + serve

```powershell
# 1) 桥接只绑本地
agy-bridge serve -addr 127.0.0.1:18766

# 2) 另开一个终端：把 18766 挂到 Tailnet HTTPS（后台常驻）
tailscale serve --bg --https=443 http://127.0.0.1:18766

# 3) 看它给了什么地址
tailscale serve status
```

输出形如：

```
https://my-pc.tailxxxx.ts.net (tailnet only)
|-- / proxy http://127.0.0.1:18766
```

## 手机端

设置 → 线路 → 新增 Tailscale：地址填 `https://my-pc.tailxxxx.ts.net`。
证书是公开 CA 签的（Let's Encrypt DNS-01），手机不用装任何自签证书。

## 注意

- **WebSocket 要被透传**：`tailscale serve` 支持 WS，无需额外配置；但别在前面再套一层会缓冲的反代。
- 只对 Tailnet 内可见（`--funnel` 才是公网，本项目**不要**用 funnel）。
- 重启后 `--bg` 的 serve 配置是持久的；`tailscale serve status` 可随时查。
- 换机器名后旧地址失效，手机里那条线路删掉重建即可。

## 排障

| 症状 | 检查 |
| --- | --- |
| 手机 404 | `tailscale serve status` 看 proxy 目标端口是不是 18766 |
| 手机 401 | 正常，说明到了 bridge；检查配对/签名 |
| 连不上 | 手机 Tailscale 是否登录同一 tailnet；`tailscale ping my-pc` |
| 流式卡顿 | 不要在前面加会 buffering 的反代；本机直连不应卡 |
