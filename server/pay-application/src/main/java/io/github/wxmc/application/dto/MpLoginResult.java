package io.github.wxmc.application.dto;

/**
 * 小程序登录结果。
 *
 * <p>刻意不返回裸 openid 让前端自己拼身份（企划书 10.2）：</p>
 * <ul>
 *   <li>{@code businessIdentity}：本系统内的业务身份（前端只认这个）；</li>
 *   <li>{@code unionid}：需要跨端识别的场景才返回；</li>
 *   <li>openid 只在服务端留档，前端拿到也无法用于其它小程序。</li>
 * </ul>
 */
public record MpLoginResult(
    String token,
    long expiresInSeconds,
    String appId,
    String businessIdentity,
    String unionid,
    Long merchantId,
    Long storeId
) {
}
