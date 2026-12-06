package io.github.wxmc.adapter.wechat.credential;

import io.github.wxmc.domain.merchant.MerchantType;

/**
 * 商户凭据（解封后的明文，仅在内存中使用）。
 *
 * <p><b>为什么凭据里放明文 PEM/APIv3 密钥</b>：数据库里存的是信封加密后的
 * {@code SealedSecret}（企划书 11.3），解密动作只能在 adapter/bootstrap 层发生，
 * 领域层甚至没有"明文密钥"这种类型。本对象只在"构造签名器/验签器"的瞬间被读取，
 * 由 bootstrap 注入的 {@link MerchantCredentialProvider} 负责解密并短时缓存。</p>
 *
 * <p>服务商/特约商户的 {@code merchantNo / appId / subAppId} 不放在这里：
 * 它们是"每次调用"的上下文，来自 domain 的 {@code ChannelContext}，避免两处口径打架。
 * 本对象只回答一件事：<b>用哪把私钥签名、用哪个密钥解密回调、用哪个序列号声明</b>。</p>
 *
 * @param merchantId     本地商户主键
 * @param merchantNo     签名用的商户号（普通商户 mchid / 服务商 sp_mchid）
 * @param merchantType   商户类型（决定走普通接口还是服务商接口）
 * @param serialNo       商户 API 证书序列号
 * @param privateKeyPem  商户 API 私钥（PKCS#8 PEM，明文，仅内存）
 * @param apiV3Key       APIv3 密钥（32 字节，回调 AEAD 解密用）
 * @param appId          公众号/小程序 appid（access_token 用）
 * @param appSecret      公众号/小程序 AppSecret（access_token 用，可为空表示不启用该能力）
 */
public record WechatMerchantCredential(
    long merchantId,
    String merchantNo,
    MerchantType merchantType,
    String serialNo,
    String privateKeyPem,
    String apiV3Key,
    String appId,
    String appSecret
) {

    /** APIv3 密钥固定 32 字节（16/24/32 是 AES 合法长度，微信只发 32 字节）。 */
    public static final int API_V3_KEY_LENGTH = 32;

    public WechatMerchantCredential {
        if (merchantId <= 0) {
            throw new IllegalArgumentException("merchantId 必须为正数");
        }
        requireText(merchantNo, "merchantNo");
        requireText(serialNo, "serialNo");
        requireText(privateKeyPem, "privateKeyPem");
        if (apiV3Key == null || apiV3Key.length() != API_V3_KEY_LENGTH) {
            throw new IllegalArgumentException("APIv3 密钥必须是 32 个字节/字符");
        }
    }

    /** 是否具备获取 access_token 的条件（需要 appid + appsecret）。 */
    public boolean canFetchAccessToken() {
        return appId != null && !appId.isBlank() && appSecret != null && !appSecret.isBlank();
    }

    /**
     * 防止凭据被打进日志或随异常堆栈外泄：只暴露可用于定位的商户号与序列号。
     * 这条覆盖是对"代码里永不出现明文密钥"的运行时补强。
     */
    @Override
    public String toString() {
        return "WechatMerchantCredential[merchantId=" + merchantId + ", mchid=" + merchantNo
            + ", serial=" + serialNo + ", apiV3Key=***, privateKey=***, appSecret=***]";
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
    }
}
