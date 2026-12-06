package io.github.wxmc.adapter.wechat.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.api.WechatApiCaller;
import io.github.wxmc.adapter.wechat.api.WechatApiException;
import io.github.wxmc.adapter.wechat.api.WechatTradeStates;
import io.github.wxmc.adapter.wechat.auth.WechatPaySigner;
import io.github.wxmc.adapter.wechat.bill.BillCsvParser;
import io.github.wxmc.adapter.wechat.bill.BillDownloader;
import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential;
import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.adapter.wechat.notify.WechatNotifyVerifier;
import io.github.wxmc.domain.channel.BillQuery;
import io.github.wxmc.domain.channel.ChannelBillFile;
import io.github.wxmc.domain.channel.ChannelContext;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.ChannelOrderQuery;
import io.github.wxmc.domain.channel.ChannelRefundResult;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.CloseCommand;
import io.github.wxmc.domain.channel.NotifyEvent;
import io.github.wxmc.domain.channel.PayChannel;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.channel.PrepayCommand;
import io.github.wxmc.domain.channel.PrepayResult;
import io.github.wxmc.domain.channel.RawNotify;
import io.github.wxmc.domain.channel.RefundCommand;
import io.github.wxmc.domain.channel.RefundState;
import io.github.wxmc.domain.channel.TradeState;
import io.github.wxmc.domain.money.Money;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 微信支付渠道实现（普通商户模式 + 服务商模式）。
 *
 * <p><b>服务商模式是这套适配里最大的坑</b>（企划书 10.1）：普通模式调
 * {@code /v3/pay/transactions/jsapi}，参数是 {@code appid + mchid + openid}；
 * 服务商模式调 {@code /v3/pay/partner/transactions/jsapi}，参数换成
 * {@code sp_appid + sp_mchid + sub_appid + sub_mchid + sub_openid}。
 * 因此本类所有下单/查单/关单路径都由 {@link ChannelContext#partnerMode()} 决定，
 * 而不是由某个配置开关决定——避免"配置写成普通模式，服务商商户全线报错"。</p>
 *
 * <p><b>一个实例只服务一个商户</b>：私钥、APIv3 密钥、平台证书缓存都是商户维度的，
 * 由 {@code WechatChannelRegistry} 按商户装配并缓存，业务层拿到的是无状态可共享的
 * {@link PayChannel}（内部字段均不可变）。</p>
 *
 * <p><b>错误语义</b>：所有失败都以 {@link ChannelException}（或其子类
 * {@link WechatApiException}）抛出，并携带 {@code retryable}；调用方据此决定
 * "重试 / 查单 / 转人工"，绝不能靠字符串匹配。</p>
 */
public final class WechatPayChannel implements PayChannel {

    private static final Logger LOG = LoggerFactory.getLogger(WechatPayChannel.class);

    private static final String JSAPI_PATH = "/v3/pay/transactions/jsapi";
    private static final String NATIVE_PATH = "/v3/pay/transactions/native";
    private static final String PARTNER_JSAPI_PATH = "/v3/pay/partner/transactions/jsapi";
    private static final String PARTNER_NATIVE_PATH = "/v3/pay/partner/transactions/native";
    private static final String QUERY_PATH = "/v3/pay/transactions/out-trade-no/";
    private static final String PARTNER_QUERY_PATH = "/v3/pay/partner/transactions/out-trade-no/";
    private static final String REFUND_PATH = "/v3/refund/domestic/refunds";
    /** 微信下发的时间一律按北京时间解析/下发，避免时区歧义（企划书 8：展示用本地时区）。 */
    private static final ZoneOffset WECHAT_OFFSET = ZoneOffset.ofHours(8);

    private final long merchantId;
    private final WechatPaySigner signer;
    private final WechatApiCaller caller;
    private final WechatNotifyVerifier notifyVerifier;
    private final BillDownloader billDownloader;
    private final Runnable credentialInvalidator;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * @param credential            商户凭据（明文仅在内存）
     * @param httpClient            传输实现（生产为 JDK HttpClient，测试为 Mock）
     * @param certManager           平台证书缓存（全局共享，按商户内部分桶）
     * @param settings              运行参数
     * @param clock                 时钟（测试可固定）
     * @param credentialInvalidator 鉴权类失败后的回调（让 registry 丢掉凭据缓存，下次重取）
     */
    public WechatPayChannel(WechatMerchantCredential credential, WechatHttpClient httpClient,
                            PlatformCertManager certManager, WechatPaySettings settings, Clock clock,
                            Runnable credentialInvalidator) {
        Objects.requireNonNull(credential, "credential");
        Objects.requireNonNull(httpClient, "httpClient");
        Objects.requireNonNull(certManager, "certManager");
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(clock, "clock");
        this.merchantId = credential.merchantId();
        this.signer = WechatPaySigner.fromPrivateKeyPem(credential.merchantNo(), credential.serialNo(),
            credential.privateKeyPem());
        this.caller = new WechatApiCaller(merchantId, httpClient, signer, certManager, settings, clock);
        this.notifyVerifier = new WechatNotifyVerifier(certManager, merchantId, credential.apiV3Key(), clock,
            settings.notifyTimestampTolerance());
        this.billDownloader = new BillDownloader(caller, httpClient, new BillCsvParser(), settings);
        this.credentialInvalidator = credentialInvalidator == null ? () -> { } : credentialInvalidator;
    }

    @Override
    public ChannelType type() {
        return ChannelType.WECHAT_PAY;
    }

    @Override
    public PrepayResult prepay(PrepayCommand command) {
        Objects.requireNonNull(command, "command");
        ChannelContext context = requireContext(command.context());
        PayMethod payMethod = Objects.requireNonNull(command.payMethod(), "payMethod");
        String path = prepayPath(context, payMethod);
        ObjectNode body = buildPrepayBody(command, context, payMethod);
        JsonNode response = execute(() -> caller.post(path, body.toString()));
        String prepayId = textOrNull(response, "prepay_id");
        String codeUrl = textOrNull(response, "code_url");
        if (prepayId == null && codeUrl == null) {
            throw new ChannelException("下单响应缺少 prepay_id/code_url", "BAD_RESPONSE", false);
        }
        return new PrepayResult(prepayId, codeUrl, command.expireAt(), response.toString());
    }

    @Override
    public ChannelOrderQuery query(String outTradeNo, ChannelContext context) {
        requireText(outTradeNo, "outTradeNo");
        ChannelContext ctx = requireContext(context);
        String path;
        if (partnerMode(ctx)) {
            path = PARTNER_QUERY_PATH + segment(outTradeNo) + "?sp_mchid=" + segment(ctx.serviceProviderNo())
                + "&sub_mchid=" + segment(ctx.merchantNo());
        } else {
            path = QUERY_PATH + segment(outTradeNo) + "?mchid=" + segment(ctx.merchantNo());
        }
        JsonNode response;
        try {
            response = execute(() -> caller.get(path));
        } catch (WechatApiException ex) {
            if (isOrderNotExist(ex)) {
                // 渠道无此单：按契约返回 NOTPAY，绝不返回 null（PayChannel 实现约定）。
                LOG.info("微信侧无此单，按 NOTPAY 处理 outTradeNo={}", outTradeNo);
                return new ChannelOrderQuery(outTradeNo, null, Money.ZERO, Money.ZERO, TradeState.NOTPAY, null, "{}");
            }
            throw ex;
        }
        JsonNode amount = response.path("amount");
        TradeState state = WechatTradeStates.toTradeState(response.path("trade_state").asText(null));
        return new ChannelOrderQuery(
            textOrNull(response, "out_trade_no") == null ? outTradeNo : textOrNull(response, "out_trade_no"),
            textOrNull(response, "transaction_id"),
            moneyOrZero(amount, "total"),
            moneyOrZero(amount, "payer_total"),
            state,
            instantOrNull(response.path("success_time").asText(null)),
            response.toString());
    }

    @Override
    public void close(CloseCommand command) {
        Objects.requireNonNull(command, "command");
        ChannelContext context = requireContext(command.context());
        requireText(command.outTradeNo(), "outTradeNo");
        ObjectNode body = objectMapper.createObjectNode();
        String path;
        if (partnerMode(context)) {
            path = PARTNER_QUERY_PATH + segment(command.outTradeNo()) + "/close";
            body.put("sp_mchid", context.serviceProviderNo());
            body.put("sub_mchid", context.merchantNo());
        } else {
            path = QUERY_PATH + segment(command.outTradeNo()) + "/close";
            body.put("mchid", context.merchantNo());
        }
        execute(() -> caller.post(path, body.toString()));
    }

    @Override
    public ChannelRefundResult refund(RefundCommand command) {
        Objects.requireNonNull(command, "command");
        ChannelContext context = requireContext(command.context());
        requireText(command.outTradeNo(), "outTradeNo");
        requireText(command.outRefundNo(), "outRefundNo");
        Objects.requireNonNull(command.refundAmount(), "refundAmount");
        Objects.requireNonNull(command.totalAmount(), "totalAmount");
        ObjectNode body = objectMapper.createObjectNode();
        body.put("out_trade_no", command.outTradeNo());
        body.put("out_refund_no", command.outRefundNo());
        if (command.reason() != null && !command.reason().isBlank()) {
            body.put("reason", command.reason());
        }
        if (command.notifyUrl() != null && !command.notifyUrl().isBlank()) {
            body.put("notify_url", command.notifyUrl());
        }
        if (partnerMode(context)) {
            body.put("sub_mchid", context.merchantNo());
        }
        ObjectNode amount = body.putObject("amount");
        amount.put("refund", command.refundAmount().cents());
        amount.put("total", command.totalAmount().cents());
        amount.put("currency", "CNY");
        JsonNode response = execute(() -> caller.post(REFUND_PATH, body.toString()));
        return toRefundResult(response);
    }

    @Override
    public ChannelRefundResult queryRefund(String outRefundNo, ChannelContext context) {
        requireText(outRefundNo, "outRefundNo");
        ChannelContext ctx = requireContext(context);
        String path = REFUND_PATH + "/" + segment(outRefundNo)
            + (partnerMode(ctx) ? "?sub_mchid=" + segment(ctx.merchantNo()) : "");
        JsonNode response = execute(() -> caller.get(path));
        return toRefundResult(response);
    }

    @Override
    public NotifyEvent parseNotify(RawNotify raw) {
        return notifyVerifier.parse(raw);
    }

    @Override
    public ChannelBillFile downloadBill(BillQuery query) {
        return billDownloader.download(query);
    }

    private String prepayPath(ChannelContext context, PayMethod payMethod) {
        boolean partner = partnerMode(context);
        return switch (payMethod) {
            case JSAPI -> partner ? PARTNER_JSAPI_PATH : JSAPI_PATH;
            case NATIVE -> partner ? PARTNER_NATIVE_PATH : NATIVE_PATH;
            default -> throw new ChannelException("当前适配层只支持 JSAPI/NATIVE 下单，收到 " + payMethod,
                "UNSUPPORTED_PAY_METHOD", false);
        };
    }

    /**
     * 组装下单报文：普通模式与服务商模式的字段集合完全不同，这里按模式分两段写，
     * 而不是"先填普通字段再覆盖"，避免把 {@code appid} 和 {@code sp_appid} 同时发给微信。
     */
    private ObjectNode buildPrepayBody(PrepayCommand command, ChannelContext context, PayMethod payMethod) {
        validatePrepayCommand(command, payMethod);
        ObjectNode body = objectMapper.createObjectNode();
        if (partnerMode(context)) {
            body.put("sp_appid", context.appId());
            body.put("sp_mchid", context.serviceProviderNo());
            body.put("sub_mchid", context.merchantNo());
            if (context.subAppId() != null && !context.subAppId().isBlank()) {
                body.put("sub_appid", context.subAppId());
            }
        } else {
            body.put("appid", context.appId());
            body.put("mchid", context.merchantNo());
        }
        body.put("description", command.description());
        body.put("out_trade_no", command.outTradeNo());
        if (command.notifyUrl() != null && !command.notifyUrl().isBlank()) {
            body.put("notify_url", command.notifyUrl());
        }
        if (command.attach() != null && !command.attach().isBlank()) {
            body.put("attach", command.attach());
        }
        if (command.expireAt() != null) {
            body.put("time_expire", DateTimeFormatter.ISO_OFFSET_DATE_TIME
                .format(command.expireAt().atOffset(WECHAT_OFFSET)));
        }
        ObjectNode amount = body.putObject("amount");
        amount.put("total", command.amount().cents());
        amount.put("currency", "CNY");
        if (payMethod == PayMethod.JSAPI) {
            ObjectNode payer = body.putObject("payer");
            payer.put(openIdField(context), command.payerOpenId());
        }
        return body;
    }

    /**
     * JSAPI 的付款人字段选择。
     *
     * <p>官方规则：服务商模式下，若 {@code sp_appid} 与 {@code sub_appid} 相同，用 {@code openid}；
     * 不同则必须用 {@code sub_openid}。把这条例外写死在适配层，业务层不需要关心
     * openid 是 per-appid 的这件事（企划书 10.2）。</p>
     */
    private static String openIdField(ChannelContext context) {
        if (!partnerMode(context)) {
            return "openid";
        }
        String subAppId = context.subAppId();
        if (subAppId == null || subAppId.isBlank() || subAppId.equals(context.appId())) {
            return "openid";
        }
        return "sub_openid";
    }

    private static void validatePrepayCommand(PrepayCommand command, PayMethod payMethod) {
        requireText(command.outTradeNo(), "outTradeNo");
        requireText(command.description(), "description");
        Objects.requireNonNull(command.amount(), "amount");
        if (!command.amount().isPositive()) {
            throw new ChannelException("下单金额必须大于 0", "PARAM_ERROR", false);
        }
        if (payMethod == PayMethod.JSAPI) {
            requireText(command.payerOpenId(), "payerOpenId");
        }
    }

    private ChannelContext requireContext(ChannelContext context) {
        Objects.requireNonNull(context, "context");
        if (context.merchantId() != merchantId) {
            throw new ChannelException("渠道上下文与商户不匹配 expected=" + merchantId + " actual="
                + context.merchantId(), "MERCHANT_MISMATCH", false);
        }
        requireText(context.appId(), "appId");
        requireText(context.merchantNo(), "merchantNo");
        if (context.partnerMode() && !context.hasCompletePartnerParams()) {
            // 服务商/特约商户模式下缺 sp_mchid 会让请求打到错误的一侧，必须在发请求前拦住。
            throw new ChannelException("服务商/特约商户模式必须提供 sp_mchid 与 sub_mchid", "PARAM_ERROR", false);
        }
        return context;
    }

    private static boolean partnerMode(ChannelContext context) {
        return context.partnerMode() && context.hasCompletePartnerParams();
    }

    private ChannelRefundResult toRefundResult(JsonNode response) {
        String status = response.path("status").asText(null);
        RefundState state = WechatTradeStates.toRefundState(status);
        String failureReason;
        if (state == RefundState.CLOSED) {
            failureReason = "渠道退款关闭";
        } else if (state == RefundState.ABNORMAL) {
            failureReason = "渠道退款异常，需人工核查（如银行卡已注销）";
        } else {
            failureReason = null;
        }
        return new ChannelRefundResult(textOrNull(response, "refund_id"), state, failureReason, response.toString());
    }

    /**
     * 统一执行入口：捕获 401/403 鉴权失败后触发凭据失效回调。
     *
     * <p>为什么需要这层：商户在后台轮换了 API 证书之后，如果适配层还拿着旧私钥签名，
     * 会拿到 401 {@code SIGN_ERROR}。此时把凭据缓存打掉，下一次请求就会重读新证书，
     * 实现"失败失效重取"，而不是等 10 分钟 TTL 自然过期。</p>
     */
    private <T> T execute(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (WechatApiException ex) {
            if (ex.httpStatus() == 401 || ex.httpStatus() == 403) {
                LOG.warn("微信返回鉴权失败，触发凭据缓存失效 merchantId={} code={}", merchantId, ex.wechatCode());
                credentialInvalidator.run();
            }
            throw ex;
        }
    }

    private static boolean isOrderNotExist(WechatApiException ex) {
        return ex.httpStatus() == 404
            || "ORDER_NOT_EXIST".equalsIgnoreCase(ex.wechatCode())
            || "ORDERNOTEXIST".equalsIgnoreCase(ex.wechatCode());
    }

    private static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    private static Money moneyOrZero(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? Money.ZERO : Money.ofCents(value.asLong());
    }

    private static Instant instantOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ex) {
            LOG.warn("微信返回的时间格式无法解析: {}", value);
            return null;
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new ChannelException(name + " 不能为空", "PARAM_ERROR", false);
        }
    }

    @Override
    public String toString() {
        return "WechatPayChannel[merchantId=" + merchantId + ", serial=" + signer.serialNo() + "]";
    }
}
