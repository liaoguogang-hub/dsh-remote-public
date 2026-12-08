# DSH Go 连接机制对照

> 目的：把 DSH Go（`packages/dsh_remote`）连接电脑端的做法，和本仓库（公共版 APK）
> 的做法摆在一起，说明**哪些值得学、哪些不适用**。
>
> 依据：`packages/dsh_remote/` 源码 + 其 README/VERIFICATION（2026-10-30，上游 `7e387df`），
> 2026-12-08 对照本仓库实现写成。

---

## 0. 一句话结论

**DSH Go 连的不是你的电脑，是「中转服务器」；而且整条链路是 Noise IK 端到端加密的。**

```
RemoteAccount ─ RemoteServerApi (REST /api/v1)
      │ connectHost
      ▼
RemoteTunnelCarrier ── DshClient / DshRpc / DshMux
      ▼
RemoteRpcClient (rpc.request/response/error, events)
      ▼
SecureChannel (Noise IK initiator, DSHF 分片)
      ▼
SecureHandshakeTransport ◀── RelayTransport (Control WS)
                         ◀── WebRtcTransport (LAN/P2P/TURN DataChannel "dsh")
```

**`SecureHandshakeTransport` 以上的所有层都不知道走的是哪条路。** Relay 与 WebRTC 可互换。

---

## 1. 连接建立的六步

`connectHost`（`packages/dsh_remote/lib/src/account/remote_account.dart:1290+`）：

| 步 | 做什么 | 失败码 |
|---|---|---|
| 1 | 取 Host 描述符，**校验 pin**（密钥指纹） | `PEER_IDENTITY_MISMATCH`（**先失败再开 socket**） |
| 2 | 建数据面：优先直连（WebRTC），否则 Relay | `HOST_OFFLINE` / token 刷新重试一次 |
| 3 | **Noise IK 握手**（客户端是 initiator） | `SECURE_CHANNEL_FAILED` |
| 4 | 能力探测：`harness.transport.describe` | `HARNESS_VERSION_INCOMPATIBLE` |
| 5 | 协商 history 模式 | `HISTORY_MODE_CHANGED`（终止性） |
| 6 | 返回 `DshClient` | — |

**第 1 步的顺序值得抄**：密钥不匹配时，一个字节都不发出去。

---

## 2. 三条传输路径

| 模式 | 载体 | 何时用 |
|---|---|---|
| `lan` / `p2p` | WebRTC DataChannel `dsh`（ordered） | 同一局域网，或能打洞 |
| `turn` | WebRTC + TURN 中继 | NAT 打不通 |
| `relay` | 服务器 Control WS，或服务器分配的 Relay 节点数据 WS | 兜底 |

- 直连失败**自动降级到 Relay**，并记录原因（`directFailed` / `turnTimeout` / `pathUnverified` …）。
- 降级后如果 DataChannel 从没开过，可以复用同一条隧道；开过则要新开。
- 客户端在启动 Noise **之前**只发一次 `transport.selected`。

---

## 3. 配对：扫电脑上的二维码

`packages/dsh_remote/lib/src/pairing/device_pairing.dart`：

1. `parsePairingScan(text)` —— 严格解析 `https://<server>/pair#v1.<ticket>`，
   **不打开这个 URL、不跟随重定向**
2. `resolvePairing(scan)` —— 只读地解析 ticket
3. 用户在手机上确认电脑（名称 + 完整指纹）
4. `claimPairing` —— 认领，返回 **8 位数字码**
5. **用户把 8 位码敲进电脑**；手机永远不代确认
6. 凭据进 `SecretStore`，Host 密钥被 pin 住

安全细节：

- ticket 放在 URL **fragment** 里（不会进服务器日志）
- `claim` / `mobile/status` / `mobile/cancel` 三个 POST 带 `X-DSH-Pairing-Proof` 签名
- 配对码只有一次机会（`PAIRING_CODE_REJECTED`）

---

## 4. 安全模型

- 设备身份（X25519）与 token **只存在 SecretStore**，键名
  `dsh_remote.v1.<sha256(origin)[:24]>.{identity,credentials,pins}`
- **Noise IK 双向认证**，双方密钥由服务器分发
- **作者自己承认的局限**：

  > E2EE does not protect against a malicious Server on first contact — the first pin trusts
  > the Server's descriptor, and the fingerprint is only 48 bits.

- 重放保护：Relay 的 `counter` 必须等于下一个 Noise 接收 nonce
- 上游 Host 对同账号的客户端**自动信任**，所以账号被接管 = Host 被接管

---

## 5. 与本仓库的对照

| 维度 | DSH Go | 公共版 APK |
|---|---|---|
| **连接对象** | Server Relay + `ds-harness-remote` Host 插件 | 自己的 `dsh web` 本地 Host，走 `/api/remote.mux` |
| **协议栈** | `harness.remote.v3` | DSH 自带 Remote API |
| **加密** | Noise IK 端到端 | **无应用层加密**（只有 TLS 保护传输） |
| **认证** | 账号 + token 自动刷新 + 密钥 pin | 单一 cookie（`/connect?token=` 换的） |
| **配对** | 扫码 + 8 位码双向确认 | 扫码 / 手输 token |
| **传输** | Relay + WebRTC(LAN/P2P/TURN) | LAN / 公网隧道 / 自定义，单通道 |
| **密钥变更检测** | `PEER_IDENTITY_MISMATCH` 硬失败 | 本版新增：authority 指纹 + 变更提示 |
| **降级原因** | `fallbackReason` 完整记录 | 本版新增：通路标签 + 降级提示 |
| **凭据存储** | SecretStore | 公共版本就无内置凭据（用户自己填） |

### 关键约束

**两者不是同一个 Host。** DSH Go 需要电脑上装 `ds-harness-remote` 插件并有配套 Server；
公共版连的是 DSH 自带的 `/api/remote.mux`。所以这**不是「谁更先进」的问题**，
而是两套面向不同场景的方案：

| | DSH Go | 公共版 APK |
|---|---|---|
| 目标场景 | 公网 Server 中转、多账号、多设备仲裁 | 一台自己的电脑 + 自建/ngrok 隧道 |
| 需要账号体系 | 是 | 否 |
| 需要 Relay 节点 | 是 | 否 |
| 传输加密 | 端到端 | 依赖 TLS + 自建隧道 |

---

## 6. 值得抄的（已在本版落地）

| DSH Go 的做法 | 本版怎么做 | 差异 |
|---|---|---|
| `PEER_IDENTITY_MISMATCH`：密钥变了先失败再开 socket | 用 Host 的 `authority`（host:port）做指纹，变了就提示 | **不硬失败**：authority 不是公钥，重装电脑端会合法地变它，硬失败会把用户锁在自己的电脑外面。改成「明确告知 + 让用户决定」 |
| `transport.selected` + `fallbackReason` | 状态栏显示「局域网 / 公网隧道 / 自定义」，LAN 不通时提示已改走隧道 | 通道数量少得多 |
| 凭据只进 SecretStore，不进源码 | 公共版本就 `AUTH_COOKIE = ""`，凭据由用户填 | 天然满足 |
| 配对要双向确认 | 沿用现有扫码 + token 流程 | 未改（公共版的威胁模型更简单） |

### 没抄的，以及为什么

| DSH Go 的 | 不抄的原因 |
|---|---|
| Noise IK 端到端加密 | 需要 **Host 端**支持。本 Host 不提供公钥，且不在我们的改造范围内。要做就得连电脑端一起改，是另一个工程 |
| WebRTC LAN/P2P/TURN | 本版是「局域网 + 公网隧道 + 自定义」三档，够用。加 WebRTC 要引入 flutter_webrtc 级别的原生依赖（DSH Go 自己就为此多了 16.467 MiB/ABI） |
| 账号体系 / 多设备仲裁 | 公共版是单人单机场景 |
| Relay 节点分配 | 公共版不走 Server Relay |

---

## 7. 指纹到底保证了什么

必须说清楚，否则会给人虚假的安全感：

- **是**：同一个地址后来连到了**另一台电脑**，用户会知道。
- **不是**：对方一定是那台电脑。authority 是 `host:port`，攻击者若在同一台机器上换了端口，
  指纹就会变；反之 authority 相同也不能证明是同一台物理机器。
- DSH Go 的 pin 是 **X25519 公钥**，那才是密码学意义上的身份。

所以本版的措辞是「这台地址现在连到的是另一台电脑」，**不是**「对方身份已验证」。

---

## 8. 参考

- `packages/dsh_remote/README.md` —— 作者的完整说明（本对照的主要依据）
- `packages/dsh_remote/VERIFICATION.md` —— 验证范围与未覆盖项
- `packages/dsh_remote/lib/src/account/remote_account.dart` —— `connectHost` 实现
- `packages/dsh_remote/lib/src/transport/relay_transport.dart` —— Control WS 帧序列
- `packages/dsh_remote/lib/src/pairing/device_pairing.dart` —— 配对流程
- `packages/dsh_remote/lib/src/crypto/noise_ik.dart` —— Noise IK 状态机
- 上游协议：<https://github.com/liguobao/ds-harness-remote/blob/main/docs/protocol.md>
