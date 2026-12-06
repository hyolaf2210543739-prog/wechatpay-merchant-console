# pay-adapter-wechat · 微信支付 APIv3 渠道适配层

> 责任边界：本模块是**唯一**允许与微信支付通信、唯一接触商户私钥/APIv3 密钥明文的代码。
> 领域层（`pay-domain`）与用例层（`pay-application`）只看到 `PayChannel` / 端口接口。

## 1. 实现清单与职责

| 包 | 类 | 职责 |
|---|---|---|
| `auth` | `WechatPaySigner` | SHA256withRSA 签名/验签；严格按官方规则拼待签名串；生成 `Authorization` 头 |
| `auth` | `AccessTokenManager` | 小程序 `access_token` 全局单点刷新（分布式锁 + 双检，提前 5 分钟） |
| `cert` | `WechatPlatformCertFetcher` | `GET /v3/certificates` → AEAD 解密 → X509 |
| `cert` | `PlatformCertManager` | 按 `serial_no` 缓存、新旧并存、未命中强制刷新一次（带节流）、到期告警钩子 |
| `notify` | `WechatNotifyVerifier` | 64KB 限制、时间戳 ±5 分钟、验签、AEAD 解密、标准化为 `NotifyEvent`（含 dedupKey） |
| `channel` | `WechatPayChannel` | `PayChannel` 实现：prepay(JSAPI/Native，普通/服务商双模式)、query、close、refund、queryRefund、parseNotify、downloadBill |
| `bill` | `BillDownloader` / `BillCsvParser` | 三类账单申请→下载→摘要校验→编码探测→解析→汇总完整性校验 |
| `api` | `WechatApiCaller` / `WechatErrorMapper` / `WechatTradeStates` | 请求签名 + 应答验签 + 错误可重试分类 + 状态归一 |
| `http` | `WechatHttpClient`（接口）/ `JdkWechatHttpClient` | 唯一允许出网的地方；强制 https、不跟随重定向、响应体上限 |
| `credential` | `MerchantCredentialProvider`（端口）/ `WechatCredentialCache` | 商户凭据（私钥 PEM / APIv3 密钥 / AppSecret）获取与短 TTL 缓存 |
| `miniprogram` | `WechatMiniProgramSessionClient` | `code → openid/unionid/session_key`（`MiniProgramSessionPort`） |
| `miniprogram` | `WechatJsapiPayParamsAdapter` | `wx.requestPayment` 参数与 `paySign`（`JsapiPayParamsPort`） |
| 根 | `WechatChannelRegistry` | `ChannelRegistry` 实现：按商户装配并缓存渠道客户端、失败失效重取 |

## 2. Bootstrap 需要提供的 Bean

```java
// 1) 商户凭据（私钥/APIv3 密钥/AppSecret 由 SecretCipher 解封；必须自行缓存 + 写审计）
@Bean MerchantCredentialProvider merchantCredentialProvider(MerchantCertRepository certs, SecretCipher cipher) { ... }

// 2) 小程序 AppSecret
@Bean MiniProgramSecretProvider miniProgramSecretProvider(MerchantRepository repo, SecretCipher cipher) { ... }

// 3) HTTP 客户端（整个进程共用一个）
@Bean(destroyMethod = "") WechatHttpClient wechatHttpClient(WechatPaySettings settings) {
    return new JdkWechatHttpClient(settings.connectTimeout(), settings.requestTimeout(), settings.maxResponseBytes());
}

// 4) 凭据缓存 + 平台证书（全局单例，按 merchantId 内部分桶）
@Bean WechatCredentialCache wechatCredentialCache(MerchantCredentialProvider p, WechatPaySettings s, Clock c) { ... }
@Bean WechatPlatformCertFetcher wechatPlatformCertFetcher(WechatCredentialCache c, WechatHttpClient h, WechatPaySettings s, Clock k) { ... }
@Bean PlatformCertManager platformCertManager(WechatPlatformCertFetcher f, WechatPaySettings s, Clock c,
                                              PlatformCertExpiryListener listener) { ... }

// 5) 渠道注册表（ChannelRegistry 端口实现）
@Bean ChannelRegistry channelRegistry(WechatCredentialCache c, WechatHttpClient h,
                                      PlatformCertManager m, WechatPaySettings s, Clock k) { ... }

// 6) access_token 中控（小程序服务端接口用，APIv3 不用它）
@Bean AccessTokenManager accessTokenManager(WechatHttpClient h, LockRegistry locks, WechatPaySettings s, Clock k) { ... }

// 7) 定时任务：每日刷新平台证书（企划书 11.3）
@Scheduled(cron = "0 30 3 * * *")
public void refreshPlatformCertificates() { registry.refreshPlatformCertificates(); }
```

`WechatMiniProgramSessionClient` 与 `WechatJsapiPayParamsAdapter` 已标注 `@Component`，
只要 `@ComponentScan` 覆盖 `io.github.wxmc.adapter.wechat` 且上面 3/2 两组 Bean 存在即可被注入
`MiniProgramApplicationService`。

## 3. 配置项（建议绑定为 `WechatPaySettings`）

| 键 | 默认值 | 说明 |
|---|---|---|
| `wxmc.wechat.pay.api-base-url` | `https://api.mch.weixin.qq.com` | 支付 APIv3 域名 |
| `wxmc.wechat.pay.token-base-url` | `https://api.weixin.qq.com` | access_token / jscode2session 域名 |
| `wxmc.wechat.pay.user-agent` | `wxmc-wechat-adapter/0.1.0` | 便于微信侧排障定位来源 |
| `wxmc.wechat.pay.connect-timeout` | `5s` | 连接超时 |
| `wxmc.wechat.pay.request-timeout` | `15s` | 请求超时（账单下载建议单独放大） |
| `wxmc.wechat.pay.max-response-bytes` | `33554432` (32MB) | 响应体上限 |
| `wxmc.wechat.pay.notify-timestamp-tolerance` | `5m` | 回调时间戳窗口（生产不要调大） |
| `wxmc.wechat.pay.platform-cert-min-refresh-interval` | `30s` | 未命中强制刷新的退避间隔 |
| `wxmc.wechat.pay.platform-cert-expiry-warning-window` | `7d` | 证书到期告警窗口 |
| `wxmc.wechat.pay.channel-cache-ttl` | `10m` | 渠道客户端本地缓存 TTL |
| `wxmc.wechat.pay.credential-cache-ttl` | `10m` | 凭据本地缓存 TTL |

## 4. 测试

```bash
source /Users/olaf/.dsh-toolchain/env.sh
cd server && mvn -B -pl pay-adapter-wechat -am verify
```

- 146 个单测，**零真实网络**：`WechatHttpClient` 用记忆型 Mock；密钥/证书在运行期用 BouncyCastle 生成（仓库中无任何密钥文件）。
- 关键交叉验证：用官方 SDK 的 `WechatPay2Credential`/`RSAVerifier` 反推待签名串，证明与官方实现逐字节一致。
