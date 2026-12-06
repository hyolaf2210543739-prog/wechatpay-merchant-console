package io.github.wxmc.adapter.wechat.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.adapter.wechat.http.WechatHttpRequest;
import io.github.wxmc.adapter.wechat.http.WechatHttpResponse;
import io.github.wxmc.adapter.wechat.http.WechatHttpTransportException;
import io.github.wxmc.application.port.LockRegistry;
import io.github.wxmc.domain.channel.ChannelException;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code access_token} 全局中控（企划书 10.7 的"每实例各自刷新 → 互相踢掉"事故防线）。
 *
 * <p><b>为什么必须单点刷新</b>：微信的 {@code access_token} 全局唯一，新获取会使旧的立即失效。
 * 4 个实例各刷各的，结果就是"消息时好时坏、日志全是 token 失效"。所以本类：</p>
 * <ul>
 *   <li>刷新动作必须持有 {@link LockRegistry} 的分布式锁（Redis 实现时跨实例互斥，
 *       单机部署退化为本地锁），锁内<b>双重检查</b>：拿到锁后先看别的实例是否已经刷过；</li>
 *   <li>缓存有效期按 {@code expires_in - 5 分钟} 计算，提前刷新避免"正在用时刚好过期"；</li>
 *   <li>刷新失败绝不返回过期 token：宁可抛错让上层重试，也不下发一个必然失败的凭据。</li>
 * </ul>
 *
 * <p><b>与支付 APIv3 的关系</b>：这个 token 属于小程序/公众号服务端接口（如订阅消息），
 * APIv3 支付调用不使用它（APIv3 用私钥签名）。两者放同一模块是因为它们共享"按商户取凭据"
 * 与"分布式锁"这两件事，但生命周期完全不同，故不做耦合。</p>
 */
public final class AccessTokenManager {

    private static final Logger LOG = LoggerFactory.getLogger(AccessTokenManager.class);

    /** 提前刷新窗口（微信有效期 7200s）。 */
    static final Duration EARLY_REFRESH = Duration.ofMinutes(5);
    private static final String LOCK_PREFIX = "wxmc:wechat:access_token:";
    private static final Duration LOCK_LEASE = Duration.ofSeconds(30);
    private static final Duration LOCK_WAIT = Duration.ofSeconds(10);

    private final WechatHttpClient httpClient;
    private final LockRegistry lockRegistry;
    private final WechatPaySettings settings;
    private final Clock clock;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ConcurrentHashMap<String, CachedToken> cache = new ConcurrentHashMap<>();

    public AccessTokenManager(WechatHttpClient httpClient, LockRegistry lockRegistry,
                              WechatPaySettings settings, Clock clock) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.lockRegistry = Objects.requireNonNull(lockRegistry, "lockRegistry");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 取可用 token。
     *
     * @param merchantId 商户主键（日志与锁的隔离维度）
     * @param appId      小程序/公众号 appid
     * @param appSecret  AppSecret（来自信封解密，仅内存）
     */
    public String accessToken(long merchantId, String appId, String appSecret) {
        requireText(appId, "appId");
        requireText(appSecret, "appSecret");
        String cacheKey = cacheKey(merchantId, appId);
        CachedToken cached = cache.get(cacheKey);
        Instant now = clock.instant();
        if (cached != null && cached.usable(now)) {
            return cached.token();
        }
        return lockRegistry.withLock(LOCK_PREFIX + cacheKey, LOCK_LEASE, LOCK_WAIT, () -> {
            CachedToken rechecked = cache.get(cacheKey);
            Instant lockNow = clock.instant();
            if (rechecked != null && rechecked.usable(lockNow)) {
                // 双重检查：另一个实例/线程已经刷过，直接用，避免"抢锁后又把别人的 token 顶掉"。
                return rechecked.token();
            }
            return fetch(cacheKey, merchantId, appId, appSecret);
        });
    }

    /** 主动失效（收到 token 失效类错误时调用），下一次取会重新刷新。 */
    public void invalidate(long merchantId, String appId) {
        String key = cacheKey(merchantId, appId);
        if (cache.remove(key) != null) {
            LOG.info("access_token 缓存已失效 merchantId={} appId={}", merchantId, appId);
        }
    }

    private String fetch(String cacheKey, long merchantId, String appId, String appSecret) {
        String url = settings.tokenBaseUrl()
            + "/cgi-bin/token?grant_type=client_credential"
            + "&appid=" + URLEncoder.encode(appId, StandardCharsets.UTF_8)
            + "&secret=" + URLEncoder.encode(appSecret, StandardCharsets.UTF_8);
        WechatHttpResponse response;
        try {
            response = httpClient.execute(WechatHttpRequest.get(url, Map.of()));
        } catch (WechatHttpTransportException ex) {
            throw new ChannelException("获取 access_token 网络失败", ex.channelCode(), ex.retryable(), ex);
        }
        JsonNode json = parse(response.bodyAsString());
        if (json.hasNonNull("errcode") && json.get("errcode").asInt() != 0) {
            int errcode = json.get("errcode").asInt();
            String errmsg = json.path("errmsg").asText("");
            LOG.warn("获取 access_token 被拒 merchantId={} errcode={} errmsg={}", merchantId, errcode, errmsg);
            throw new ChannelException("获取 access_token 失败: " + errcode + " " + errmsg,
                "ACCESS_TOKEN_" + errcode, retryableErrcode(errcode));
        }
        String token = json.path("access_token").asText(null);
        long expiresIn = json.path("expires_in").asLong(7200L);
        if (token == null || token.isBlank()) {
            throw new ChannelException("获取 access_token 响应缺少 access_token", "ACCESS_TOKEN_MISSING", true);
        }
        Instant expiresAt = clock.instant().plusSeconds(expiresIn);
        cache.put(cacheKey, new CachedToken(token, expiresAt));
        LOG.info("access_token 已刷新 merchantId={} expiresIn={}s", merchantId, expiresIn);
        return token;
    }

    private JsonNode parse(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (IOException ex) {
            throw new ChannelException("access_token 响应不是合法 JSON", "ACCESS_TOKEN_BAD_RESPONSE", true, ex);
        }
    }

    /** {@code -1} 系统繁忙、{@code 45009}/{@code 45011} 频率限制可重试；其余（appid/secret 错）不可重试。 */
    private static boolean retryableErrcode(int errcode) {
        return errcode == -1 || errcode == 45009 || errcode == 45011;
    }

    private static String cacheKey(long merchantId, String appId) {
        return merchantId + ":" + appId;
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
    }

    private record CachedToken(String token, Instant expiresAt) {

        boolean usable(Instant now) {
            return now.isBefore(expiresAt.minus(EARLY_REFRESH));
        }
    }
}
