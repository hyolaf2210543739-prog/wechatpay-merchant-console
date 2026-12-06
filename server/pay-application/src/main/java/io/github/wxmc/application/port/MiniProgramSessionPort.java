package io.github.wxmc.application.port;

/**
 * 小程序登录态交换端口（{@code wx.login} 的 code → openid/unionid）。
 *
 * <p>关键安全约束：{@code session_key} <b>只在服务端持有</b>，绝不返回前端
 * （企划书 10.7：session_key 下发前端等于把用户数据解密能力交出去）。
 * 因此本端口返回的 {@link SessionResult#sessionKey()} 只允许在服务端内存中短暂使用。</p>
 *
 * <p>另外 {@code code} 是一次性的（5 分钟有效，用一次即失效），
 * 因此调用方必须把"同 code 重复登录"视为正常错误而不是系统故障。</p>
 */
public interface MiniProgramSessionPort {

    /**
     * 交换登录态。
     *
     * @param appId 小程序 appid
     * @param code  {@code wx.login} 返回的一次性 code
     */
    SessionResult exchange(String appId, String code);

    /**
     * 登录态交换结果。
     *
     * @param sessionKey 会话密钥（仅服务端使用，禁止下发）
     * @param unionid    同一开放平台下才存在
     */
    record SessionResult(String appId, String openid, String unionid, String sessionKey) {
    }
}
