package io.github.wxmc.adapter.wechat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.auth.WechatPayHeaders;
import io.github.wxmc.adapter.wechat.auth.WechatPaySigner;
import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.adapter.wechat.http.WechatHttpMethod;
import io.github.wxmc.adapter.wechat.http.WechatHttpRequest;
import io.github.wxmc.adapter.wechat.http.WechatHttpResponse;
import io.github.wxmc.adapter.wechat.http.WechatHttpTransportException;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 单个商户的 APIv3 调用器：签名 → 发送 → 校验应答签名 → 错误分类 → 解析 JSON。
 *
 * <p>把这条流水线集中在一个类里，是为了让 {@code WechatPayChannel} 的每个方法只剩
 * "拼业务报文 / 读业务字段"，不重复实现签名与错误处理——这类重复最容易出现
 * "某个接口忘了验应答签名"的漏网。</p>
 *
 * <p><b>应答也要验签</b>：APIv3 的成功/失败响应都带 {@code Wechatpay-Signature}。
 * 只做请求签名而不验应答，等于只防"别人伪造回调"、不防"中间人改应答"，
 * 而金额字段恰恰在应答里。若响应没有签名头（少数接口/网关），本类跳过校验并记 debug 日志。</p>
 */
public final class WechatApiCaller {

    private static final Logger LOG = LoggerFactory.getLogger(WechatApiCaller.class);
    private static final JsonNode EMPTY = new ObjectMapper().createObjectNode();

    private final long merchantId;
    private final WechatHttpClient httpClient;
    private final WechatPaySigner signer;
    private final PlatformCertManager certManager;
    private final WechatPaySettings settings;
    private final Clock clock;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public WechatApiCaller(long merchantId, WechatHttpClient httpClient, WechatPaySigner signer,
                           PlatformCertManager certManager, WechatPaySettings settings, Clock clock) {
        this.merchantId = merchantId;
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.certManager = Objects.requireNonNull(certManager, "certManager");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** GET 一个相对路径（含 query），返回解析后的 JSON；204/空体返回空对象。 */
    public JsonNode get(String pathAndQuery) {
        return send(WechatHttpMethod.GET, pathAndQuery, "");
    }

    /** POST JSON 报文，返回解析后的 JSON；204/空体返回空对象。 */
    public JsonNode post(String pathAndQuery, String jsonBody) {
        return send(WechatHttpMethod.POST, pathAndQuery, jsonBody == null ? "" : jsonBody);
    }

    private JsonNode send(WechatHttpMethod method, String pathAndQuery, String body) {
        String authorization = signer.authorizationHeader(method.verb(), pathAndQuery, body);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(WechatPayHeaders.AUTHORIZATION, authorization);
        headers.put(WechatPayHeaders.ACCEPT, WechatPayHeaders.APPLICATION_JSON);
        headers.put(WechatPayHeaders.USER_AGENT, settings.userAgent());
        if (method == WechatHttpMethod.POST) {
            headers.put(WechatPayHeaders.CONTENT_TYPE, WechatPayHeaders.APPLICATION_JSON);
        }
        WechatHttpRequest request = new WechatHttpRequest(method, settings.apiBaseUrl() + pathAndQuery, headers,
            body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        WechatHttpResponse response;
        try {
            response = httpClient.execute(request);
        } catch (WechatHttpTransportException ex) {
            throw WechatErrorMapper.transport(ex);
        }
        verifyResponseSignature(response);
        String requestId = response.header(WechatPayHeaders.REQUEST_ID);
        if (!response.isSuccessful()) {
            throw WechatErrorMapper.fromResponse(response.statusCode(), response.bodyAsString(), requestId);
        }
        return parseJson(response.bodyAsString());
    }

    private void verifyResponseSignature(WechatHttpResponse response) {
        String signature = response.header(WechatPayHeaders.WECHATPAY_SIGNATURE);
        if (signature == null || signature.isBlank()) {
            LOG.debug("响应未带 Wechatpay-Signature，跳过验签 merchantId={} status={}", merchantId,
                response.statusCode());
            return;
        }
        String serial = response.header(WechatPayHeaders.WECHATPAY_SERIAL);
        String timestamp = response.header(WechatPayHeaders.WECHATPAY_TIMESTAMP);
        String nonce = response.header(WechatPayHeaders.WECHATPAY_NONCE);
        if (serial == null || timestamp == null || nonce == null) {
            throw WechatErrorMapper.responseSignatureInvalid("缺少 Wechatpay-Serial/Timestamp/Nonce 头");
        }
        X509Certificate certificate = certManager.requireCertificate(merchantId, serial);
        String message = WechatPaySigner.buildNotifyMessage(timestamp, nonce, response.bodyAsString());
        if (!WechatPaySigner.verify(message, signature, certificate.getPublicKey())) {
            throw WechatErrorMapper.responseSignatureInvalid("serial=" + serial + " status=" + response.statusCode());
        }
        LOG.debug("应答验签通过 merchantId={} serial={}", merchantId, serial);
    }

    private JsonNode parseJson(String body) {
        if (body == null || body.isBlank()) {
            return EMPTY;
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            return node == null ? EMPTY : node;
        } catch (IOException ex) {
            // 成功状态码却不是 JSON：属于协议级异常，按"不可重试"上报（重试同样拿不到合法报文）。
            throw new WechatApiException("微信支付响应不是合法 JSON", 0, "BAD_RESPONSE", null, null, false, ex);
        }
    }

    public long merchantId() {
        return merchantId;
    }

    /** 当前时间（供渠道类统一时间口径，测试可注入固定时钟）。 */
    public Clock clock() {
        return clock;
    }
}
