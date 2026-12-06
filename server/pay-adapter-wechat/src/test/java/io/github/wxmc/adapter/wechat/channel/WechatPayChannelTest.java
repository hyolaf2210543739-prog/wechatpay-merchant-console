package io.github.wxmc.adapter.wechat.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.api.WechatApiException;
import io.github.wxmc.adapter.wechat.auth.WechatPaySigner;
import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.support.FakeCertificateSource;
import io.github.wxmc.adapter.wechat.support.MockWechatHttpClient;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.adapter.wechat.support.TestCertificates;
import io.github.wxmc.adapter.wechat.support.WechatTestFixtures;
import io.github.wxmc.domain.channel.ChannelContext;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.ChannelOrderQuery;
import io.github.wxmc.domain.channel.ChannelRefundResult;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.CloseCommand;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.channel.PrepayCommand;
import io.github.wxmc.domain.channel.PrepayResult;
import io.github.wxmc.domain.channel.RefundCommand;
import io.github.wxmc.domain.channel.RefundState;
import io.github.wxmc.domain.channel.TradeState;
import io.github.wxmc.domain.merchant.MerchantType;
import io.github.wxmc.domain.money.Money;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 微信支付渠道接口测试（全程 Mock HTTP，绝不访问真实网络）。
 *
 * <p>重点覆盖企划书 10.1 的"最大坑"：普通模式与服务商模式是两套参数、两套路径。
 * 断言直接落在"请求路径 + 报文关键字段"上，因为这两处写错的表现都是线上报错且
 * 报错信息不提示原因（{@code APPID_MCHID_NOT_MATCH}）。</p>
 */
class WechatPayChannelTest {

    private static final TestCertificates MERCHANT = TestCertificates.generate("WXMC-MERCHANT", 365);
    private static final TestCertificates PLATFORM = TestCertificates.generate("WXMC-PLATFORM", 365);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MockWechatHttpClient http = new MockWechatHttpClient();
    private final MutableClock clock = MutableClock.at("2026-12-06T00:00:00Z");
    private final AtomicBoolean credentialInvalidated = new AtomicBoolean();

    @Test
    @DisplayName("普通模式 JSAPI 下单：路径与参数为 appid/mchid/openid")
    void prepay_jsapi_in_normal_mode() {
        http.enqueueJson("{\"prepay_id\":\"wx201410272009395522657a690389285100\"}");
        WechatPayChannel channel = channel();

        PrepayResult result = channel.prepay(prepayCommand(normalContext(), PayMethod.JSAPI));

        assertThat(result.prepayId()).isEqualTo("wx201410272009395522657a690389285100");
        assertThat(http.lastRequest().url()).endsWith("/v3/pay/transactions/jsapi");
        assertThat(http.lastRequest().header("Authorization")).startsWith("WECHATPAY2-SHA256-RSA2048 ");
        JsonNode body = bodyOf(http.lastRequest().body());
        assertThat(body.path("appid").asText()).isEqualTo(WechatTestFixtures.APP_ID);
        assertThat(body.path("mchid").asText()).isEqualTo(WechatTestFixtures.MERCHANT_NO);
        assertThat(body.path("payer").path("openid").asText()).isEqualTo("oUpF8uMuAJO_M2pxb1Q9zNjWeS6o");
        assertThat(body.path("amount").path("total").asLong()).isEqualTo(10_000L);
        assertThat(body.path("amount").path("currency").asText()).isEqualTo("CNY");
        assertThat(body.path("notify_url").asText()).isEqualTo("https://pay.example.com/notify/wechat");
        assertThat(body.has("sp_appid")).isFalse();
    }

    @Test
    @DisplayName("服务商模式 JSAPI 下单：路径为 partner，参数为 sp_*/sub_*")
    void prepay_jsapi_in_partner_mode() {
        http.enqueueJson("{\"prepay_id\":\"wx-partner-prepay\"}");
        WechatPayChannel channel = channel();

        channel.prepay(prepayCommand(partnerContext(), PayMethod.JSAPI));

        assertThat(http.lastRequest().url()).endsWith("/v3/pay/partner/transactions/jsapi");
        JsonNode body = bodyOf(http.lastRequest().body());
        assertThat(body.path("sp_appid").asText()).isEqualTo(WechatTestFixtures.APP_ID);
        assertThat(body.path("sp_mchid").asText()).isEqualTo(WechatTestFixtures.SERVICE_PROVIDER_NO);
        assertThat(body.path("sub_mchid").asText()).isEqualTo(WechatTestFixtures.MERCHANT_NO);
        assertThat(body.path("sub_appid").asText()).isEqualTo(WechatTestFixtures.SUB_APP_ID);
        assertThat(body.path("payer").path("sub_openid").asText()).isEqualTo("oUpF8uMuAJO_M2pxb1Q9zNjWeS6o");
        assertThat(body.has("appid")).as("服务商模式不能同时下发 appid").isFalse();
        assertThat(body.has("mchid")).isFalse();
    }

    @Test
    @DisplayName("服务商模式且 sub_appid 与 sp_appid 相同时用 openid（官方规则）")
    void prepay_partner_mode_uses_openid_when_app_ids_equal() {
        http.enqueueJson("{\"prepay_id\":\"wx-partner-prepay\"}");
        WechatPayChannel channel = channel();
        ChannelContext context = new ChannelContext(WechatTestFixtures.MERCHANT_ID, WechatTestFixtures.MERCHANT_NO,
            MerchantType.SUB_MERCHANT, WechatTestFixtures.SERVICE_PROVIDER_NO, WechatTestFixtures.APP_ID,
            WechatTestFixtures.APP_ID);

        channel.prepay(prepayCommand(context, PayMethod.JSAPI));

        JsonNode body = bodyOf(http.lastRequest().body());
        assertThat(body.path("payer").path("openid").asText()).isNotBlank();
        assertThat(body.path("payer").has("sub_openid")).isFalse();
    }

    @Test
    @DisplayName("Native 下单返回 code_url，且不带 payer 字段")
    void prepay_native_returns_code_url() {
        http.enqueueJson("{\"code_url\":\"weixin://wxpay/bizpayurl?pr=abc\"}");
        WechatPayChannel channel = channel();

        PrepayResult result = channel.prepay(prepayCommand(normalContext(), PayMethod.NATIVE));

        assertThat(result.codeUrl()).isEqualTo("weixin://wxpay/bizpayurl?pr=abc");
        assertThat(result.prepayId()).isNull();
        assertThat(http.lastRequest().url()).endsWith("/v3/pay/transactions/native");
        assertThat(bodyOf(http.lastRequest().body()).has("payer")).isFalse();
    }

    @Test
    @DisplayName("H5/APP 未实现：明确抛不可重试异常，而不是静默发错报文")
    void unsupported_pay_method_is_rejected() {
        assertThatThrownBy(() -> channel().prepay(prepayCommand(normalContext(), PayMethod.H5)))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.channelCode()).isEqualTo("UNSUPPORTED_PAY_METHOD");
                assertThat(ex.retryable()).isFalse();
            });
        assertThat(http.callCount()).isZero();
    }

    @Test
    @DisplayName("金额为 0 或缺少 openid：下单前就拒绝（不把错误留给微信）")
    void invalid_prepay_command_is_rejected_locally() {
        PrepayCommand zeroAmount = new PrepayCommand(normalContext(), "T001", Money.ZERO, "测试商品",
            "oUpF8uMuAJO_M2pxb1Q9zNjWeS6o", PayMethod.JSAPI, Instant.parse("2026-12-06T02:00:00Z"), null,
            "https://pay.example.com/notify/wechat");
        PrepayCommand noOpenId = new PrepayCommand(normalContext(), "T001", Money.ofCents(100), "测试商品",
            null, PayMethod.JSAPI, null, null, "https://pay.example.com/notify/wechat");

        assertThatThrownBy(() -> channel().prepay(zeroAmount)).isInstanceOf(ChannelException.class);
        assertThatThrownBy(() -> channel().prepay(noOpenId)).isInstanceOf(ChannelException.class);
        assertThat(http.callCount()).isZero();
    }

    @Test
    @DisplayName("主动查单：解析状态、金额与到账时间")
    void query_parses_trade_state_and_amounts() {
        http.enqueueJson("{\"out_trade_no\":\"T20261206001\","
            + "\"transaction_id\":\"4200000001202612060001\",\"trade_state\":\"SUCCESS\","
            + "\"success_time\":\"2026-12-06T07:59:00+08:00\","
            + "\"amount\":{\"total\":12345,\"payer_total\":12000,\"currency\":\"CNY\"}}");
        WechatPayChannel channel = channel();

        ChannelOrderQuery query = channel.query("T20261206001", normalContext());

        assertThat(query.outTradeNo()).isEqualTo("T20261206001");
        assertThat(query.transactionId()).isEqualTo("4200000001202612060001");
        assertThat(query.state()).isEqualTo(TradeState.SUCCESS);
        assertThat(query.amount().cents()).isEqualTo(12_345L);
        assertThat(query.paidAmount().cents()).isEqualTo(12_000L);
        assertThat(query.paidAt()).isEqualTo(Instant.parse("2026-12-05T23:59:00Z"));
        assertThat(http.lastRequest().url())
            .endsWith("/v3/pay/transactions/out-trade-no/T20261206001?mchid=" + WechatTestFixtures.MERCHANT_NO);
    }

    @Test
    @DisplayName("服务商模式查单：路径与 query 参数带 sp_mchid/sub_mchid")
    void query_in_partner_mode() {
        http.enqueueJson("{\"out_trade_no\":\"T1\",\"trade_state\":\"NOTPAY\",\"amount\":{\"total\":100}}");

        channel().query("T1", partnerContext());

        assertThat(http.lastRequest().url())
            .contains("/v3/pay/partner/transactions/out-trade-no/T1")
            .contains("sp_mchid=" + WechatTestFixtures.SERVICE_PROVIDER_NO)
            .contains("sub_mchid=" + WechatTestFixtures.MERCHANT_NO);
    }

    @Test
    @DisplayName("渠道无此单：返回 NOTPAY，不返回 null（PayChannel 实现约定）")
    void query_missing_order_returns_notpay() {
        http.enqueueStatus(404, "{\"code\":\"ORDER_NOT_EXIST\",\"message\":\"订单不存在\"}");
        WechatPayChannel channel = channel();

        ChannelOrderQuery query = channel.query("T404", normalContext());

        assertThat(query.state()).isEqualTo(TradeState.NOTPAY);
        assertThat(query.amount().isZero()).isTrue();
        assertThat(query.rawJson()).isNotBlank();
    }

    @Test
    @DisplayName("关单：普通模式下发 mchid，服务商模式下发 sp_mchid/sub_mchid")
    void close_posts_correct_identity() {
        http.enqueueStatus(204, "");
        WechatPayChannel channel = channel();

        channel.close(new CloseCommand(normalContext(), "T001"));
        assertThat(http.lastRequest().url()).endsWith("/v3/pay/transactions/out-trade-no/T001/close");
        assertThat(bodyOf(http.lastRequest().body()).path("mchid").asText())
            .isEqualTo(WechatTestFixtures.MERCHANT_NO);

        http.enqueueStatus(204, "");
        channel.close(new CloseCommand(partnerContext(), "T002"));
        assertThat(http.lastRequest().url()).endsWith("/v3/pay/partner/transactions/out-trade-no/T002/close");
        JsonNode body = bodyOf(http.lastRequest().body());
        assertThat(body.path("sp_mchid").asText()).isEqualTo(WechatTestFixtures.SERVICE_PROVIDER_NO);
        assertThat(body.path("sub_mchid").asText()).isEqualTo(WechatTestFixtures.MERCHANT_NO);
    }

    @Test
    @DisplayName("退款：处理中映射 PROCESSING，成功映射 SUCCESS")
    void refund_maps_status() {
        http.enqueueJson("{\"refund_id\":\"5030000001202612060001\",\"out_refund_no\":\"R001\","
            + "\"status\":\"PROCESSING\"}");
        WechatPayChannel channel = channel();

        ChannelRefundResult processing = channel.refund(refundCommand(normalContext()));
        assertThat(processing.channelRefundId()).isEqualTo("5030000001202612060001");
        assertThat(processing.state()).isEqualTo(RefundState.PROCESSING);
        assertThat(processing.failureReason()).isNull();
        assertThat(http.lastRequest().url()).endsWith("/v3/refund/domestic/refunds");
        JsonNode body = bodyOf(http.lastRequest().body());
        assertThat(body.path("out_refund_no").asText()).isEqualTo("R001");
        assertThat(body.path("amount").path("refund").asLong()).isEqualTo(5_000L);
        assertThat(body.path("amount").path("total").asLong()).isEqualTo(12_345L);

        http.enqueueJson("{\"refund_id\":\"5030000001202612060002\",\"out_refund_no\":\"R002\","
            + "\"status\":\"SUCCESS\"}");
        assertThat(channel.refund(refundCommand(normalContext())).state()).isEqualTo(RefundState.SUCCESS);
    }

    @Test
    @DisplayName("退款查询：服务商模式带 sub_mchid")
    void query_refund_paths() {
        http.enqueueJson("{\"refund_id\":\"5030000001\",\"status\":\"ABNORMAL\"}");

        ChannelRefundResult result = channel().queryRefund("R001", partnerContext());

        assertThat(result.state()).isEqualTo(RefundState.ABNORMAL);
        assertThat(result.failureReason()).contains("人工核查");
        assertThat(http.lastRequest().url())
            .contains("/v3/refund/domestic/refunds/R001")
            .contains("sub_mchid=" + WechatTestFixtures.MERCHANT_NO);
    }

    @Test
    @DisplayName("应答验签：签名正确才接受，签名被篡改直接拒绝")
    void verifies_response_signature() {
        String body = "{\"prepay_id\":\"wx-signed\"}";
        http.enqueueBytes(200, body.getBytes(StandardCharsets.UTF_8), signedHeaders(body));
        WechatPayChannel channel = channel();

        PrepayResult result = channel.prepay(prepayCommand(normalContext(), PayMethod.JSAPI));
        assertThat(result.prepayId()).isEqualTo("wx-signed");

        http.enqueueBytes(200, body.getBytes(StandardCharsets.UTF_8),
            signedHeaders("{\"prepay_id\":\"wx-other\"}"));
        assertThatThrownBy(() -> channel.prepay(prepayCommand(normalContext(), PayMethod.JSAPI)))
            .isInstanceOfSatisfying(WechatApiException.class, ex -> {
                assertThat(ex.channelCode()).isEqualTo("RESPONSE_SIGNATURE_INVALID");
                assertThat(ex.retryable()).isFalse();
            });
    }

    @Test
    @DisplayName("错误映射：5xx/SYSTEM_ERROR 可重试，PARAM_ERROR 不可重试且保留 channelCode")
    void maps_wechat_errors() {
        http.enqueueStatus(500, "{\"code\":\"SYSTEM_ERROR\",\"message\":\"系统错误\"}");
        assertThatThrownBy(() -> channel().prepay(prepayCommand(normalContext(), PayMethod.JSAPI)))
            .isInstanceOfSatisfying(WechatApiException.class, ex -> {
                assertThat(ex.retryable()).isTrue();
                assertThat(ex.channelCode()).isEqualTo("SYSTEM_ERROR");
                assertThat(ex.httpStatus()).isEqualTo(500);
            });

        http.enqueueStatus(400, "{\"code\":\"PARAM_ERROR\",\"message\":\"参数错误\"}");
        assertThatThrownBy(() -> channel().prepay(prepayCommand(normalContext(), PayMethod.JSAPI)))
            .isInstanceOfSatisfying(WechatApiException.class, ex -> {
                assertThat(ex.retryable()).isFalse();
                assertThat(ex.channelCode()).isEqualTo("PARAM_ERROR");
                assertThat(ex.configurationProblem()).isTrue();
            });
    }

    @Test
    @DisplayName("网络失败：可重试，不让上层把抖动当终态")
    void transport_failure_is_retryable() {
        http.enqueueTransportFailure("NETWORK_TIMEOUT", true);

        assertThatThrownBy(() -> channel().query("T001", normalContext()))
            .isInstanceOfSatisfying(WechatApiException.class, ex -> assertThat(ex.retryable()).isTrue());
    }

    @Test
    @DisplayName("401 鉴权失败触发凭据失效回调（商户轮换证书后自愈）")
    void unauthorized_triggers_credential_invalidation() {
        http.enqueueStatus(401, "{\"code\":\"SIGN_ERROR\",\"message\":\"签名错误\"}");

        assertThatThrownBy(() -> channel().query("T001", normalContext()))
            .isInstanceOf(WechatApiException.class);
        assertThat(credentialInvalidated).isTrue();
    }

    @Test
    @DisplayName("上下文商户与渠道实例不一致：立即拒绝（防止串商户下单）")
    void merchant_mismatch_is_rejected() {
        ChannelContext other = new ChannelContext(999L, WechatTestFixtures.MERCHANT_NO, MerchantType.NORMAL,
            null, WechatTestFixtures.APP_ID, null);

        assertThatThrownBy(() -> channel().query("T001", other))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.channelCode()).isEqualTo("MERCHANT_MISMATCH");
                assertThat(ex.retryable()).isFalse();
            });
        assertThat(http.callCount()).isZero();
    }

    @Test
    @DisplayName("服务商模式缺少 sp_mchid：参数错误，不发请求")
    void partner_context_without_service_provider_is_rejected() {
        ChannelContext incomplete = new ChannelContext(WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.MERCHANT_NO, MerchantType.SUB_MERCHANT, null, WechatTestFixtures.APP_ID,
            WechatTestFixtures.SUB_APP_ID);

        assertThatThrownBy(() -> channel().prepay(prepayCommand(incomplete, PayMethod.JSAPI)))
            .isInstanceOfSatisfying(ChannelException.class, ex -> assertThat(ex.retryable()).isFalse());
        assertThat(http.callCount()).isZero();
    }

    @Test
    @DisplayName("渠道类型固定为微信支付")
    void type_is_wechat_pay() {
        assertThat(channel().type()).isEqualTo(ChannelType.WECHAT_PAY);
    }

    private WechatPayChannel channel() {
        PlatformCertManager certManager = WechatTestFixtures.certManager(
            new FakeCertificateSource(List.of(WechatTestFixtures.platformCertificate(PLATFORM))), clock);
        return new WechatPayChannel(WechatTestFixtures.credential(MERCHANT), http, certManager,
            WechatPaySettings.defaults(), clock, () -> credentialInvalidated.set(true));
    }

    private Map<String, String> signedHeaders(String body) {
        String timestamp = String.valueOf(clock.instant().getEpochSecond());
        String nonce = "response-nonce";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Wechatpay-Timestamp", timestamp);
        headers.put("Wechatpay-Nonce", nonce);
        headers.put("Wechatpay-Serial", PLATFORM.serialNo());
        headers.put("Wechatpay-Signature", PLATFORM.sign(WechatPaySigner.buildNotifyMessage(timestamp, nonce, body)));
        return headers;
    }

    private static JsonNode bodyOf(byte[] body) {
        try {
            return MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("请求体不是合法 JSON", ex);
        }
    }

    private static ChannelContext normalContext() {
        return new ChannelContext(WechatTestFixtures.MERCHANT_ID, WechatTestFixtures.MERCHANT_NO,
            MerchantType.NORMAL, null, WechatTestFixtures.APP_ID, null);
    }

    private static ChannelContext partnerContext() {
        return new ChannelContext(WechatTestFixtures.MERCHANT_ID, WechatTestFixtures.MERCHANT_NO,
            MerchantType.SUB_MERCHANT, WechatTestFixtures.SERVICE_PROVIDER_NO, WechatTestFixtures.APP_ID,
            WechatTestFixtures.SUB_APP_ID);
    }

    private static PrepayCommand prepayCommand(ChannelContext context, PayMethod payMethod) {
        return new PrepayCommand(context, "T20261206001", Money.ofCents(10_000), "测试商品",
            "oUpF8uMuAJO_M2pxb1Q9zNjWeS6o", payMethod, Instant.parse("2026-12-06T02:00:00Z"), "attach-1",
            "https://pay.example.com/notify/wechat");
    }

    private static RefundCommand refundCommand(ChannelContext context) {
        return new RefundCommand(context, "T20261206001", "R001", Money.ofCents(5_000), Money.ofCents(12_345),
            "用户申请退款", "https://pay.example.com/notify/wechat");
    }

    @Test
    @DisplayName("过期时间按北京时间下发（RFC3339，含偏移）")
    void time_expire_is_rfc3339_with_offset() {
        http.enqueueJson("{\"prepay_id\":\"wx-1\"}");

        channel().prepay(prepayCommand(normalContext(), PayMethod.JSAPI));

        assertThat(bodyOf(http.lastRequest().body()).path("time_expire").asText())
            .isEqualTo("2026-12-06T10:00:00+08:00");
    }

    @Test
    @DisplayName("超时设置可配置，默认 15 秒（不设超时等于把线程挂死）")
    void settings_have_sane_timeouts() {
        WechatPaySettings settings = WechatPaySettings.builder()
            .requestTimeout(Duration.ofSeconds(3))
            .build();

        assertThat(settings.requestTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(WechatPaySettings.defaults().requestTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(WechatPaySettings.defaults().notifyTimestampTolerance()).isEqualTo(Duration.ofMinutes(5));
    }
}
