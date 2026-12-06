package io.github.wxmc.adapter.wechat.credential;

/**
 * 商户凭据提供端口（由 bootstrap 实现）。
 *
 * <p>适配层自己定义这个端口而不是复用 application 层仓储，是为了保持依赖方向：
 * "怎么解密、从哪张表取"属于装配细节，微信适配层只声明它需要什么。
 * 预期实现方式（写在本模块 README/报告里给 bootstrap 同学）：</p>
 * <pre>
 *   merchant_cert（ACTIVE 且未过期）→ SealedSecret 私钥 → SecretCipher.open() → PEM
 *   merchant.api_v3_key（SealedSecret） → SecretCipher.open()
 *   app_secret（SealedSecret） → SecretCipher.open()
 * </pre>
 *
 * <p>实现方应当自己做缓存（解密是慢操作且要写审计）；本模块的
 * {@link WechatCredentialCache} 只提供一层短 TTL 的本地缓冲，不能替代实现方的审计要求。</p>
 *
 * <p>找不到可用凭据时必须抛 {@code ChannelException}（{@code retryable=false}），
 * 不要返回 {@code null}——"证书没配"和"证书配错"要能被区分成同一类明确故障。</p>
 */
@FunctionalInterface
public interface MerchantCredentialProvider {

    /**
     * 载入商户凭据。
     *
     * @param merchantId 本地商户主键
     * @return 永不为 {@code null}
     */
    WechatMerchantCredential load(long merchantId);
}
