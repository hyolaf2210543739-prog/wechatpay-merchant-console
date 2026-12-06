package io.github.wxmc.adapter.wechat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.wechat.http.WechatHttpTransportException;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 微信错误 → "可重试/不可重试"的映射（企划书 6 与 13.4 的核心口径之一）。
 *
 * <p><b>为什么这个分类值得单独一个类</b>：资金系统最常见的资损来源就是"把不可重试的错误重试了"
 * （例如 {@code PARAM_ERROR} 的退款被反复重发），或者"把可重试的当终态"（5xx 直接判失败，
 * 结果钱扣了单没成）。分类规则集中在这里，任何新错误码只改一处，并由单测矩阵兜住。</p>
 *
 * <p>规则与企划书一致：网络超时、5xx、{@code SYSTEM_ERROR} 可重试；
 * {@code PARAM_ERROR}、{@code APPID_MCHID_NOT_MATCH}、{@code NOT_ENOUGH} 等业务错误不可重试。</p>
 */
public final class WechatErrorMapper {

    private static final Logger LOG = LoggerFactory.getLogger(WechatErrorMapper.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_BODY_IN_MESSAGE = 512;

    /**
     * 可重试的微信错误码：微信侧/银行侧的临时问题，重试有意义。
     *
     * <p>刻意<b>不</b>包含 {@code PARAM_ERROR}、{@code APPID_MCHID_NOT_MATCH}、{@code NOT_ENOUGH}、
     * {@code ORDER_CLOSED}、{@code ORDER_PAID}：这些重试只会放大问题。</p>
     */
    private static final Set<String> RETRYABLE_CODES = Set.of(
        "SYSTEM_ERROR",
        "FREQUENCY_LIMITED",
        "RATE_LIMIT_EXCEEDED",
        "INTERNAL_ERROR",
        "SERVICE_UNAVAILABLE");

    /** 高频踩坑码 → 排查提示（企划书 10.7 的坑表固化到这里，省去每次重新查文档）。 */
    private static final Map<String, String> HINTS = Map.of(
        "APPID_MCHID_NOT_MATCH", "sub_appid 与服务商 appid 未完成授权绑定，或 appid/mchid 不匹配（企划书 10.1 ②）",
        "PARAM_ERROR", "请求参数不合法，检查字段名/长度/枚举值；重试无用",
        "NOT_ENOUGH", "商户账户余额不足，充值后重新发起",
        "MCH_NOT_EXISTS", "商户号不存在或未开通对应产品权限",
        "ORDER_CLOSED", "订单已关闭，需重新下单",
        "ORDER_PAID", "订单已支付，勿重复支付",
        "INVALID_REQUEST", "请求非法，检查 URL 与 HTTP 方法是否与文档一致",
        "SIGN_ERROR", "签名错误：检查私钥、证书序列号与待签名串拼接",
        "FREQUENCY_LIMITED", "调用频率超限，退避后重试");

    private WechatErrorMapper() {
    }

    /** 微信错误码本身是否可重试（与 HTTP 状态码无关的业务语义）。 */
    public static boolean isRetryableCode(String wechatCode) {
        return wechatCode != null && RETRYABLE_CODES.contains(wechatCode.toUpperCase(Locale.ROOT));
    }

    /** 综合 HTTP 状态与业务码判断可重试性。 */
    public static boolean isRetryable(int httpStatus, String wechatCode) {
        if (httpStatus >= 500 || httpStatus == 429 || httpStatus == 408) {
            return true;
        }
        return isRetryableCode(wechatCode);
    }

    /**
     * 把微信的错误响应翻译成类型化异常。
     *
     * @param httpStatus   HTTP 状态码
     * @param responseBody 响应体（通常是 {@code {"code":"...","message":"..."}}）
     * @param requestId    微信 Request-ID（可为 null）
     */
    public static WechatApiException fromResponse(int httpStatus, String responseBody, String requestId) {
        String code = null;
        String message = null;
        if (responseBody != null && responseBody.strip().startsWith("{")) {
            try {
                JsonNode json = MAPPER.readTree(responseBody);
                code = json.hasNonNull("code") ? json.get("code").asText() : null;
                message = json.hasNonNull("message") ? json.get("message").asText() : null;
            } catch (IOException ex) {
                LOG.warn("微信错误响应不是合法 JSON status={} requestId={}", httpStatus, requestId);
                message = truncate(responseBody);
            }
        } else if (responseBody != null && !responseBody.isBlank()) {
            message = truncate(responseBody);
        }
        boolean retryable = isRetryable(httpStatus, code);
        String hint = code == null ? "" : HINTS.getOrDefault(code, "");
        String text = "微信支付失败 status=" + httpStatus
            + (code == null ? "" : " code=" + code)
            + (message == null || message.isBlank() ? "" : " message=" + message)
            + (hint.isBlank() ? "" : " 提示: " + hint)
            + (requestId == null ? "" : " requestId=" + requestId);
        if (retryable) {
            LOG.warn("{} [可重试]", text);
        } else {
            LOG.error("{} [不可重试]", text);
        }
        return new WechatApiException(text, httpStatus, code, message, requestId, retryable, null);
    }

    /**
     * 传输层失败 → 可重试异常。
     *
     * <p>网络失败一律按可重试处理，但调用方重试时必须依赖 {@code out_trade_no} /
     * {@code out_refund_no} 的幂等语义，而不是"重试就不会重复扣款"的假设
     * （这正是"先建本地单再请求微信"的原因，企划书 5.3 第 3 条）。</p>
     */
    public static WechatApiException transport(WechatHttpTransportException cause) {
        return new WechatApiException("微信支付网络失败: " + cause.getMessage(), 0, null, null, null,
            cause.retryable(), cause);
    }

    /** 应答验签失败：重试无意义，必须人工确认证书链与中间人风险。 */
    public static WechatApiException responseSignatureInvalid(String detail) {
        LOG.error("微信支付应答验签失败 detail={}", detail);
        return new WechatApiException("微信支付应答验签失败: " + detail, 0, "RESPONSE_SIGNATURE_INVALID", null,
            null, false, null);
    }

    private static String truncate(String value) {
        return value.length() > MAX_BODY_IN_MESSAGE ? value.substring(0, MAX_BODY_IN_MESSAGE) + "..." : value;
    }
}
