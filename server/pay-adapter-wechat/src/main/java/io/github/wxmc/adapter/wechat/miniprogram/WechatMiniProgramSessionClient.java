package io.github.wxmc.adapter.wechat.miniprogram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.adapter.wechat.http.WechatHttpRequest;
import io.github.wxmc.adapter.wechat.http.WechatHttpResponse;
import io.github.wxmc.adapter.wechat.http.WechatHttpTransportException;
import io.github.wxmc.application.port.MiniProgramSessionPort;
import io.github.wxmc.domain.channel.ChannelException;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code wx.login} 的 code → openid/unionid/session_key（{@code /sns/jscode2session}）。
 *
 * <p><b>三条硬约束</b>（企划书 10.2 / 10.7）：</p>
 * <ol>
 *   <li>{@code session_key} 只在服务端持有，绝不返回前端、绝不落日志。本类日志里只出现
 *       openid 的前 6 位，用来在排障时区分"是哪个用户"，又不构成可直接用于关联的完整标识；</li>
 *   <li>{@code code} 一次性（5 分钟、用一次即失效）：{@code 40029}/{@code 40163} 属于
 *       <b>正常业务错误</b>，必须不可重试，否则前端重试只会继续失败并放大日志；</li>
 *   <li>openid 是 per-appid 的，同一个人在另一个小程序里 openid 完全不同，
 *       所以结果里必须带上 appId 供上层做 {@code (appid, openid)} 联合唯一。</li>
 * </ol>
 *
 * <p>本类是 Spring 组件：bootstrap 需要提供 {@link MiniProgramSecretProvider}、
 * {@code WechatHttpClient}、{@code WechatPaySettings} 三个 Bean。</p>
 */
@Component
public final class WechatMiniProgramSessionClient implements MiniProgramSessionPort {

    private static final Logger LOG = LoggerFactory.getLogger(WechatMiniProgramSessionClient.class);

    private static final String SESSION_PATH = "/sns/jscode2session";
    private static final int OPENID_LOG_PREFIX = 6;

    /** {@code code} 无效（过期/伪造）。 */
    static final int ERRCODE_INVALID_CODE = 40029;
    /** {@code code} 已被使用过（一次性语义）。 */
    static final int ERRCODE_CODE_USED = 40163;
    /** 接口调用频率超限（这里按业务错误处理：重试只会加剧限流）。 */
    static final int ERRCODE_FREQUENCY_LIMITED = 45009;
    /** 微信侧系统繁忙：唯一值得重试的错误。 */
    static final int ERRCODE_SYSTEM_BUSY = -1;

    private final MiniProgramSecretProvider secretProvider;
    private final WechatHttpClient httpClient;
    private final WechatPaySettings settings;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public WechatMiniProgramSessionClient(MiniProgramSecretProvider secretProvider, WechatHttpClient httpClient,
                                          WechatPaySettings settings) {
        this.secretProvider = Objects.requireNonNull(secretProvider, "secretProvider");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    @Override
    public SessionResult exchange(String appId, String code) {
        requireText(appId, "appId");
        requireText(code, "code");
        String appSecret = secretProvider.appSecretOf(appId);
        requireText(appSecret, "appSecret");
        String url = settings.tokenBaseUrl() + SESSION_PATH
            + "?appid=" + URLEncoder.encode(appId, StandardCharsets.UTF_8)
            + "&secret=" + URLEncoder.encode(appSecret, StandardCharsets.UTF_8)
            + "&js_code=" + URLEncoder.encode(code, StandardCharsets.UTF_8)
            + "&grant_type=authorization_code";
        WechatHttpResponse response;
        try {
            response = httpClient.execute(WechatHttpRequest.get(url, Map.of()));
        } catch (WechatHttpTransportException ex) {
            throw new ChannelException("小程序登录态交换网络失败", ex.channelCode(), ex.retryable(), ex);
        }
        if (!response.isSuccessful()) {
            throw new ChannelException("小程序登录态交换失败 status=" + response.statusCode(),
                "MINIPROGRAM_HTTP_" + response.statusCode(), response.statusCode() >= 500);
        }
        return parse(appId, response.bodyAsString());
    }

    private SessionResult parse(String appId, String body) {
        JsonNode json;
        try {
            json = objectMapper.readTree(body);
        } catch (IOException ex) {
            throw new ChannelException("小程序登录态响应不是合法 JSON", "MINIPROGRAM_BAD_RESPONSE", true, ex);
        }
        int errcode = json.path("errcode").asInt(0);
        if (errcode != 0) {
            String errmsg = json.path("errmsg").asText("");
            LOG.warn("小程序登录态交换被拒 appId={} errcode={} errmsg={}", appId, errcode, errmsg);
            throw new ChannelException("小程序登录态交换失败: " + errcode + " " + errmsg,
                "MINIPROGRAM_" + errcode, retryable(errcode));
        }
        String openid = json.path("openid").asText(null);
        if (openid == null || openid.isBlank()) {
            // 没有 openid 的"成功"不可信：宁可失败，也不能让上层拿到一个空身份建单。
            throw new ChannelException("小程序登录态响应缺少 openid", "MINIPROGRAM_MISSING_OPENID", true);
        }
        String unionid = json.path("unionid").asText(null);
        String sessionKey = json.path("session_key").asText(null);
        LOG.info("小程序登录态交换成功 appId={} openidPrefix={} hasUnionId={} hasSessionKey={}", appId,
            mask(openid), unionid != null && !unionid.isBlank(), sessionKey != null && !sessionKey.isBlank());
        return new SessionResult(appId, openid, unionid == null || unionid.isBlank() ? null : unionid, sessionKey);
    }

    /**
     * 只有微信侧"系统繁忙"值得重试；{@code code} 类错误重试无意义（code 一次性），
     * 限流类错误重试只会加剧限流，因此同样不可重试。
     */
    static boolean retryable(int errcode) {
        return errcode == ERRCODE_SYSTEM_BUSY;
    }

    /** openid 只保留前 6 位（足够区分用户，但不足以作为可关联的完整标识落在日志里）。 */
    static String mask(String openid) {
        if (openid == null) {
            return "-";
        }
        return openid.length() <= OPENID_LOG_PREFIX ? openid + "***" : openid.substring(0, OPENID_LOG_PREFIX) + "***";
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new ChannelException(name + " 不能为空", "PARAM_ERROR", false);
        }
    }
}
