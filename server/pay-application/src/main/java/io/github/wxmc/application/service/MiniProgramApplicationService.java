package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.CreateOrderCommand;
import io.github.wxmc.application.dto.MpLoginResult;
import io.github.wxmc.application.dto.MpPrepayResult;
import io.github.wxmc.application.dto.PrepayView;
import io.github.wxmc.application.dto.PrecheckResult;
import io.github.wxmc.application.port.JsapiPayParamsPort;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.MiniProgramSessionPort;
import io.github.wxmc.application.port.MpSessionTokenPort;
import io.github.wxmc.application.port.MpUserRepository;
import io.github.wxmc.application.port.NotifyUrlProvider;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.StoreRepository;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantStatus;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.store.Store;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 小程序端接入用例（企划书 10.8 的六个能力）。
 *
 * <p>这一层存在的意义是把"小程序世界"和"资金世界"隔开：</p>
 * <ul>
 *   <li>小程序端只关心"能不能调起来、能不能付完"；</li>
 *   <li>资金世界只关心"钱对不对、状态可不可信"；</li>
 *   <li>两者的桥是"一次登录态 + 一条本地支付单"，
 *       而不是把管理端的权限模型泄漏给前端。</li>
 * </ul>
 */
public class MiniProgramApplicationService {

    /** 小程序端单笔上限（与接口参数校验一致，避免前端传超限才发现）。 */
    private static final long MAX_ORDER_AMOUNT_CENTS = Money.MAX_TRANSACTION_CENTS;

    /** 门店切换列表上限：小程序端只做"选一家店"，不做门店管理。 */
    private static final int STORE_LIST_LIMIT = 100;

    private final MerchantRepository merchants;
    private final StoreRepository stores;
    private final MpUserRepository mpUsers;
    private final MiniProgramSessionPort sessionPort;
    private final MpSessionTokenPort tokenPort;
    private final JsapiPayParamsPort payParamsPort;
    private final OrderApplicationService orderService;
    private final PaymentOrderRepository orders;
    private final NotifyUrlProvider notifyUrlProvider;
    private final Clock clock;

    public MiniProgramApplicationService(MerchantRepository merchants, StoreRepository stores,
                                         MpUserRepository mpUsers, MiniProgramSessionPort sessionPort,
                                         MpSessionTokenPort tokenPort, JsapiPayParamsPort payParamsPort,
                                         OrderApplicationService orderService, PaymentOrderRepository orders,
                                         NotifyUrlProvider notifyUrlProvider, Clock clock) {
        this.merchants = merchants;
        this.stores = stores;
        this.mpUsers = mpUsers;
        this.sessionPort = sessionPort;
        this.tokenPort = tokenPort;
        this.payParamsPort = payParamsPort;
        this.orderService = orderService;
        this.orders = orders;
        this.notifyUrlProvider = notifyUrlProvider;
        this.clock = clock;
    }

    /**
     * 能力 3：用户身份接口（入参 code，出参业务身份 + unionid）。
     *
     * <p>后端把 {@code (appid, openid)} 落库并生成"本系统内的业务身份"，
     * 前端不需要、也不应该知道 openid（企划书 10.2）。</p>
     */
    public MpLoginResult login(String appId, String code) {
        if (appId == null || appId.isBlank()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "缺少 appid");
        }
        if (code == null || code.isBlank()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "缺少 wx.login 的 code");
        }
        MiniProgramSessionPort.SessionResult session = sessionPort.exchange(appId, code);
        Instant now = clock.instant();
        MpUserRepository.MpUser existing = mpUsers.findByAppIdAndOpenId(appId, session.openid()).orElse(null);
        String businessId = existing == null || existing.businessId() == null
            ? "mp-" + appId + "-" + Integer.toHexString(
                (session.openid() + appId).hashCode())
            : existing.businessId();
        long mpUserId = mpUsers.upsert(new MpUserRepository.MpUser(existing == null ? 0L : existing.id(),
            existing == null ? "0" : existing.tenantId(), appId, session.openid(), session.unionid(),
            businessId, existing == null ? null : existing.merchantId(),
            existing == null ? null : existing.storeId(), now, now));
        MpSessionTokenPort.IssuedMpToken token = tokenPort.issue(mpUserId, appId, session.openid());
        return new MpLoginResult(token.token(),
            Math.max(0L, token.expiresAt().getEpochSecond() - now.getEpochSecond()),
            appId, businessId, session.unionid(),
            existing == null ? null : existing.merchantId(),
            existing == null ? null : existing.storeId());
    }

    /**
     * 能力 4：可支付性预检（商户状态、金额上限、参数完整性前置校验）。
     */
    public PrecheckResult precheck(long merchantId, Long storeId, long amountCents) {
        List<String> reasons = new ArrayList<>();
        Optional<Merchant> maybeMerchant = merchants.findById(merchantId);
        if (maybeMerchant.isEmpty()) {
            reasons.add("商户不存在");
        } else {
            Merchant merchant = maybeMerchant.orElseThrow();
            if (merchant.status() != MerchantStatus.ACTIVE) {
                reasons.add("商户当前状态为 " + merchant.status() + "，暂不可支付");
            }
            if (merchant.type() == io.github.wxmc.domain.merchant.MerchantType.SUB_MERCHANT
                && !merchant.subAppIdBound()) {
                reasons.add("商户尚未完成 sub_appid 授权绑定（直接下单会得到 APPID_MCHID_NOT_MATCH）");
            }
        }
        if (amountCents <= 0L) {
            reasons.add("金额必须大于 0");
        }
        if (amountCents > MAX_ORDER_AMOUNT_CENTS) {
            reasons.add("单笔金额超过上限 100 万元");
        }
        return reasons.isEmpty() ? PrecheckResult.ok(MAX_ORDER_AMOUNT_CENTS)
            : PrecheckResult.reject(reasons, MAX_ORDER_AMOUNT_CENTS);
    }

    /**
     * 能力 1：统一下单——前端只传商品与门店，后台自动路由到对应 sub_mchid。
     */
    public MpPrepayResult createOrder(String appId, MpOrderCommand command, MpClaimsHolder claims,
                                      String traceId, String ip) {
        Objects.requireNonNull(command, "command");
        PrecheckResult precheck = precheck(command.merchantId(), command.storeId(), command.amountCents());
        if (!precheck.payable()) {
            boolean amountIssue = precheck.reasons().stream().anyMatch(reason -> reason.contains("金额"));
            throw new DomainException(amountIssue ? ErrorCodes.ORDER_AMOUNT_INVALID : ErrorCodes.MERCHANT_DISABLED,
                String.join("；", precheck.reasons()));
        }
        Merchant merchant = merchants.findById(command.merchantId())
            .orElseThrow(() -> new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "商户不存在"));
        AuditContext context = AuditContext.api(traceId, appId, ip);
        PrepayView prepay = orderService.createOrder(new CreateOrderCommand(merchant.id(), command.storeId(),
            appId, merchant.subAppId(), command.amountCents(), PayMethod.JSAPI, command.description(),
            claims.openid(), command.attach(), notifyUrlProvider.forMerchant(merchant.id())), DataScope.all(),
            context);
        if (prepay.prepayId() == null) {
            throw new DomainException(ErrorCodes.ORDER_CHANNEL_ERROR, prepay.message());
        }
        return new MpPrepayResult(prepay.outTradeNo(),
            payParamsPort.buildPayParams(merchant.id(), appId, prepay.prepayId()),
            prepay.status().name(), prepay.expireAt() == null ? 0L : prepay.expireAt().getEpochSecond());
    }

    /**
     * 能力 2：支付结果查询（供前端轮询，返回明确终态）。
     *
     * <p>只允许查自己的单：用 {@code payer_open_id} 与令牌里的 openid 比对，
     * 防止枚举单号看到别人的订单（横向越权）。</p>
     */
    public OrderStatusView orderStatus(String outTradeNo, MpClaimsHolder claims) {
        PaymentOrder order = orders.findByOutTradeNo(outTradeNo)
            .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在"));
        if (claims.openid() != null && !claims.openid().equals(order.payerOpenId())) {
            // 不暴露"订单存在但不属于你"的细节
            throw new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在");
        }
        return new OrderStatusView(order.outTradeNo(), order.status().name(),
            order.amount().cents(), order.paidAmount().cents(), order.paidAt(), order.status().isTerminal());
    }

    /**
     * 能力 5：门店/商户列表（支撑多门店切换，企划书 10.8 ⑤）。
     *
     * <p>只返回<b>可下单</b>的门店：停用门店还出现在切换列表里，用户选完才会在预检处
     * 被拒——那是最糟的错误暴露时机（已经选好商品、点进支付了）。</p>
     *
     * <p><b>为什么商户一家门店都没建时退回一条"商户级"记录（{@code storeId=null}）</b>：
     * 这是升级前的既有契约，小程序首屏依赖它就能直接下单（订单允许 storeId 为空）。
     * 若改成返回空数组，所有还没配门店的存量商户在升级瞬间会"看不到任何门店、无法下单"。
     * 兼容旧行为是刻意的，等门店成为必填项后可以删掉这个分支。</p>
     */
    public List<StoreView> stores(long merchantId) {
        Merchant merchant = merchants.findById(merchantId)
            .orElseThrow(() -> new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "商户不存在"));
        if (merchant.status() != MerchantStatus.ACTIVE) {
            return List.of();
        }
        List<Store> active = stores.listByMerchant(merchantId, false, STORE_LIST_LIMIT);
        if (active.isEmpty()) {
            return List.of(new StoreView(merchant.id(), null, merchant.name(), merchant.merchantNo(), null, null));
        }
        return active.stream()
            .map(store -> new StoreView(merchant.id(), store.id(), merchant.name(), merchant.merchantNo(),
                store.storeName(), store.storeCode()))
            .toList();
    }

    /** 小程序令牌声明（避免应用层依赖 web 的安全上下文）。 */
    public record MpClaimsHolder(long mpUserId, String appId, String openid) {
    }

    /** 下单命令（小程序侧只允许传这些字段）。 */
    public record MpOrderCommand(long merchantId, Long storeId, long amountCents, String description,
                                 String attach) {
    }

    /** 订单状态视图（小程序轮询用）。 */
    public record OrderStatusView(String outTradeNo, String status, long amountCents, long paidAmountCents,
                                  Instant paidAt, boolean terminal) {
    }

    /**
     * 门店视图（小程序切换列表的一行）。
     *
     * <p>{@code storeName}/{@code storeCode} 是<b>追加</b>字段：老前端只读前四个字段，
     * 新增字段不影响既有渲染；{@code storeId} 仍可能为 {@code null}（商户尚未建门店时的
     * 商户级记录，见 {@link #stores(long)}）。</p>
     */
    public record StoreView(long merchantId, Long storeId, String merchantName, String merchantNo,
                            String storeName, String storeCode) {
    }
}
