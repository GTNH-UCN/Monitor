# Cloudflare Tunnel 与 Cloudflare Access 部署运维指南

本文档记录 GTNH Monitor 通过 **Cloudflare Tunnel（`cloudflared`）+ Cloudflare Access** 对外提供 HTTPS 访问的标准接入方案、安全配置与日常排障方式。

---

## 1. 架构概览

```text
玩家浏览器
  │  HTTPS (可由客户端代理加速至最近 CF 边缘)
  ▼
Cloudflare Edge + Cloudflare Access (Zero Trust 身份认证 + 静态资源缓存)
  │  出站加密隧道 (HTTP/2 over TCP 7844)
  ▼
游戏服务器本机 cloudflared.service
  │  回环 HTTP (Host: <你的域名>)
  ▼
GTNH Monitor 内置 HTTP 服务 (127.0.0.1:18080)
```

优势：
- **零公网暴露面**：游戏服务器和 NAS 均无需开放公网端口或维护公网证书。
- **双重防护**：Cloudflare Access 作为外层访问门禁，GTNH Monitor 保留自身账号、会话 Cookie（`HttpOnly; SameSite=Strict; Secure`）、CSRF 与 `Host`/`Origin` 校验。
- **高延迟链路友好**：后端提供静态资源预压缩 Gzip、只读 API 的弱 ETag/`304 Not Modified` + Gzip、图标 `public, immutable` 一年缓存，前端配合分级轮询（3s/15s、元数据 30s、详情历史 10s）与单页 500 条分页。

---

## 2. Cloudflare Zero Trust 侧配置要点

1. **创建 Tunnel**：在 Cloudflare Zero Trust → Networks → Tunnels 创建新隧道并获取 Token。
2. **Public Hostname**：
   - 域名：例如 `gtnh.rkto.cc`
   - Service Type：`HTTP`
   - URL：`127.0.0.1:18080`
   - 保持默认透传 `Host` 头（与 `gtnhmonitor.json` 中的 `web.publicBaseUrl` 一致）。
3. **Cloudflare Access**：
   - 为该域名创建 Self-hosted Application，配置允许访问的成员策略（Email OTP / GitHub / Google 等）。
   - 建议开启合适的 Session Duration（如 7 天或 30 天），减少日常重登频次；外层授权过期时，前端会自动识别 `302` 重定向或 HTML 登录页并提示「刷新重新验证」，不会误清空站内登录态。
4. **缓存规则（推荐）**：
   - `/assets/*` 与 `/api/v1/resources/*`（内容哈希不可变静态文件与图标）：允许边缘缓存，尊重源站 `Cache-Control: public, max-age=31536000, immutable`。
   - `/manifest.webmanifest` 与 `/sw.js`：保持默认遵循源站 `Cache-Control: no-cache`，切勿强制设为 `immutable`，以免前端升级后 PWA 清单与 Service Worker 无法及时刷新。
   - `/api/v1/*` 其余接口：保持默认不缓存（Bypass），由浏览器与源站直接协商弱 ETag/`304`。

---

## 3. 游戏服务器侧安装与配置

### 3.1 配置 Mod 对外入口

在 MC 实例的 `config/gtnhmonitor.json` 中设置 `web.publicBaseUrl`（不含末尾斜杠，443 端口不带端口号）：

```json
{
  "web": {
    "publicBaseUrl": "https://gtnh.rkto.cc"
  }
}
```

> 修改后通过 MCSManager 重启游戏服或在控制台执行 `/gtmon reload` 生效。若该值与实际访问域名不一致，后端会以 `403 untrusted_host` / `403 untrusted_origin` 拒绝请求。

### 3.2 安全存放 Tunnel Token

将 Cloudflare Tunnel Token 写入仅 `root` 可读的环境文件 `/etc/cloudflared/token.env`（不要把 Token 写进 systemd unit 或命令行参数，以免出现在 `ps` 输出中）：

```bash
sudo install -d -m 700 -o root -g root /etc/cloudflared
sudo sh -c 'umask 077; printf "TUNNEL_TOKEN=%s\n" "<替换为你的_CF_TUNNEL_TOKEN>" > /etc/cloudflared/token.env'
```

### 3.3 安装 `cloudflared` 与 systemd 服务

下载官方 Linux `amd64` 二进制至 `/usr/local/bin/cloudflared`：

```bash
sudo curl -fsSL https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64 -o /usr/local/bin/cloudflared.new
sudo chmod 755 /usr/local/bin/cloudflared.new
sudo mv /usr/local/bin/cloudflared.new /usr/local/bin/cloudflared
/usr/local/bin/cloudflared --version
```

创建 `/etc/systemd/system/cloudflared.service`：

```ini
[Unit]
Description=Cloudflare Tunnel for GTNH Monitor
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
EnvironmentFile=/etc/cloudflared/token.env
ExecStart=/usr/local/bin/cloudflared tunnel --no-autoupdate --protocol http2 run
Restart=on-failure
RestartSec=5s
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true

[Install]
WantedBy=multi-user.target
```

> **为什么显式指定 `--protocol http2`**：国内机房（含雨云）出站 UDP 7844（QUIC）通常受限或丢包严重；使用 `--protocol http2` 走 TCP 7844 可避免启动期反复回退并显著提升长连接稳定性。

启用并启动服务：

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now cloudflared.service
```

---

## 4. 验证与常见排障

### 4.1 检查隧道注册状态

```bash
sudo systemctl status cloudflared.service --no-pager
sudo journalctl -u cloudflared.service -n 30 --no-pager
```

正常情况下日志中应出现多条 `Registered tunnel connection ... protocol=http2`。

### 4.2 本机回环与 Host 头校验

```bash
curl --compressed -i -H 'Host: gtnh.rkto.cc' -H 'Accept-Encoding: gzip' 'http://127.0.0.1:18080/api/v1/machines?limit=500'
curl -i -H 'Host: gtnh.rkto.cc' http://127.0.0.1:18080/healthz
```

预期返回 `200 OK`，`/api/v1/machines` 响应带 `ETag: W/"..."`、`Vary: Accept-Encoding, Cookie` 及（体量 `>= 1024B` 时）`Content-Encoding: gzip`。

### 4.3 公网入口检查

```bash
curl -sSI https://gtnh.rkto.cc/ | head -n 10
```

未携带 `CF_Authorization` Cookie 时应返回 `302` 跳转至 `https://<team>.cloudflareaccess.com/cdn-cgi/access/login/...`。

### 4.4 常见故障速查

| 现象 | 排查方向 |
| --- | --- |
| 公网返回 `502 Bad Gateway` | 检查 GTNH 服务是否在运行、本机 `127.0.0.1:18080` 是否监听，以及 CF Public Hostname 是否指向 `http://127.0.0.1:18080` |
| 登录后写操作报 `403 untrusted_host` / `untrusted_origin` | 核对 `config/gtnhmonitor.json` 中 `web.publicBaseUrl` 是否与浏览器地址栏完全一致（含 `https://`，不含尾斜杠） |
| 隧道持续报 QUIC 失败或断流 | 确认 `cloudflared.service` 已带 `--protocol http2`，并测试 `region1.v2.argotunnel.com:7844` TCP 连通性 |
| 停用隧道回退 | `sudo systemctl disable --now cloudflared.service`；若切回旧反代入口，同步改回 `web.publicBaseUrl` 并重启/重载 |
