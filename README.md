# OkHttp Retry Lab

这个小程序用于验证 OkHttp `retryOnConnectionFailure` 透明重试对非幂等提交接口的影响。

## 运行

默认使用内置 Java `ServerSocket` 服务端：

```powershell
.\gradlew.bat run
```

指定 OkHttp 版本：

```powershell
.\gradlew.bat run "-PokhttpVersion=3.14.9"
.\gradlew.bat run "-PokhttpVersion=4.12.0"
.\gradlew.bat run "-PokhttpVersion=5.3.2"
```

使用 Node.js HTTP 服务端：

```powershell
node .\node-server.js 18080
.\gradlew.bat run "-PokhttpVersion=3.14.9" --args="--server-url http://127.0.0.1:18080"
.\gradlew.bat run "-PokhttpVersion=4.12.0" --args="--server-url http://127.0.0.1:18080"
.\gradlew.bat run "-PokhttpVersion=5.3.2" --args="--server-url http://127.0.0.1:18080"
```

按文章方式使用 Node `net` 服务端。该模式由 Java 程序自动启动 Node 子进程，服务端收到第一段 TCP data 后立即 `socket.destroy()`，并使用 `localhost` 触发 IPv4/IPv6 route fallback：

```powershell
.\gradlew.bat run "-PokhttpVersion=3.14.9" --args="--article-probe-port 3011"
.\gradlew.bat run "-PokhttpVersion=4.12.0" --args="--article-probe-port 3012"
.\gradlew.bat run "-PokhttpVersion=5.3.2" --args="--article-probe-port 3013"
```

## 已验证结论

在 OkHttp `3.14.9`、`4.12.0` 和 `5.3.2` 下，本项目验证到：

- `localhost` 同时解析到 IPv4/IPv6 route 时，如果服务端收到第一段 TCP data 后立即断开，默认 `retryOnConnectionFailure=true` 会让同一个 POST 被发送两次。例如一次到 `127.0.0.1`，另一次到 `::1`。
- 服务端第一次返回 `408 Request Timeout` 时，默认 `retryOnConnectionFailure=true` 会重发可重放 POST，服务端收到两次相同 body 和相同 `Idempotency-Key`。
- 固定单 IP，例如 `127.0.0.1`，且服务端完整读完 POST 后直接断开，本项目没有观察到 OkHttp 自动重发。
- 设置 `retryOnConnectionFailure(false)` 后，上述 route fallback 和 `408` 场景都不会自动重发。
- one-shot 请求体可以阻止 `408` 场景下的自动重发。

因此，OkHttp 的透明重试不是 bug，但它对非幂等 POST 是真实风险源。App 业务层只调用一次，不代表后端一定只收到一次。

## 可能导致重复提交的来源

OkHttp 透明重试相关：

- 一个域名解析到多个 IP，或同时有 IPv4/IPv6。
- stale pooled connection，也就是连接池里的旧连接已被服务端、NAT、代理、LB 或 VPN 关闭。
- proxy fallback，例如系统代理、VPN、企业网关、抓包代理等提供了多个可尝试 route。
- 服务端、网关或代理返回 `408 Request Timeout`。

非 OkHttp 来源：

- App 业务层、Repository、协程/Rx、Retrofit wrapper、WorkManager 自己重试。
- 用户重复点击或页面恢复后再次提交。
- Nginx、Envoy、API Gateway、LB 做 upstream retry。
- 后端异步任务、消息队列或数据库写入重复。
- 客户端请求已被后端处理，但响应丢失，用户或业务流程再次发起提交。

## 对 xxxx.com 的检查

当前环境下查询结果：

```text
xxxx.com A    123.123.123.123
xxxx.com AAAA 无
```

本地 DNS、Google DNS `8.8.8.8`、Cloudflare DNS `1.1.1.1` 查询到的 A 记录一致。当前看它不是多 IP，也不是 IPv4/IPv6 双栈。

这只能说明当前网络环境下没有多 route 基础条件。用户 VPN、运营商 DNS、代理或企业网关仍可能改变客户端实际 route。

## 处理建议

对重要非幂等提交接口，建议使用关闭透明重试的 client：

```java
OkHttpClient noRetryClient = baseClient.newBuilder()
    .retryOnConnectionFailure(false)
    .build();
```

保留默认重试给普通查询接口。提交订单、扣款、创建申请、提交授信资料、修改关键状态等接口使用 `noRetryClient`。

后端仍然必须做幂等，因为关闭 OkHttp 重试不能防住用户重复提交、业务层重试、网关 retry、消息重复消费等问题。

推荐请求携带：

```text
Idempotency-Key
X-Biz-Submit-Id
X-Http-Attempt-Id
```

建议语义：

- `X-Biz-Submit-Id`：一次业务提交生成一次，自动重试或手动恢复时保持不变。
- `X-Http-Attempt-Id`：每次真正发 HTTP 请求生成一次，用于区分是否新建了请求。
- `Idempotency-Key`：后端幂等键，可以和 `X-Biz-Submit-Id` 相同。

如果后端发现重复但第一次已成功处理，不应让客户端卡死。更好的响应方式是返回原始成功结果，或返回明确的“已提交/已处理”状态，并让客户端进入成功后的流程。

## 排查建议

后端和网关日志记录：

```text
time
path
Idempotency-Key
X-Biz-Submit-Id
X-Http-Attempt-Id
userId
businessId
clientIp
User-Agent
X-Forwarded-For
request body hash
response status
gateway/upstream status
```

客户端临时加 OkHttp `EventListener`，重点记录：

```text
dnsEnd
connectStart
connectFailed
requestHeadersStart
requestBodyStart
requestBodyEnd
responseFailed
callFailed
```

判断方式：

- 同一个 `X-Biz-Submit-Id` 多次出现，说明同一业务提交进入后端多次。
- 同一个 `X-Biz-Submit-Id` 且同一个 `X-Http-Attempt-Id` 多次出现，更像 OkHttp 透明重试、代理重放或网关重试。
- 同一个 `X-Biz-Submit-Id` 但不同 `X-Http-Attempt-Id`，更像业务层、用户操作、恢复流程或任务补偿重新发起 HTTP。
- 1 秒内重复更像自动重试、route fallback、网关 retry。
- 十几秒重复不能排除 OkHttp，但更需要对照 `connectTimeout`、`readTimeout`、`writeTimeout`、`callTimeout`。如果不匹配 timeout，更应排查业务重试、网关长重试、异步任务和后端处理链路。
