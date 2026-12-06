package io.github.wxmc.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.application.fake.AuthFakes;
import io.github.wxmc.application.fake.CallLog;
import io.github.wxmc.application.fake.EventQueueFake;
import io.github.wxmc.application.fake.FakeAuditLogRepository;
import io.github.wxmc.application.fake.FakeChannel;
import io.github.wxmc.application.fake.FakeChannelRegistry;
import io.github.wxmc.application.fake.FakeLiveMetricsCache;
import io.github.wxmc.application.fake.FakeLoginAttemptStore;
import io.github.wxmc.application.fake.FakeMerchantCertRepository;
import io.github.wxmc.application.fake.FakeMerchantRepository;
import io.github.wxmc.application.fake.FakeMerchantSecretRepository;
import io.github.wxmc.application.fake.FakeNotifyLogRepository;
import io.github.wxmc.application.fake.FakePaymentOrderRepository;
import io.github.wxmc.application.fake.FakeReconcileRepository;
import io.github.wxmc.application.fake.FakeRefundOrderRepository;
import io.github.wxmc.application.fake.FakeStoreRepository;
import io.github.wxmc.application.fake.FakeReportDailyRepository;
import io.github.wxmc.application.fake.FakeSecretCipher;
import io.github.wxmc.application.fake.FakeTransactionManager;
import io.github.wxmc.application.fake.FakeUserRepository;
import io.github.wxmc.application.fake.MiniProgramFakes;
import io.github.wxmc.application.fake.MutableClock;
import io.github.wxmc.application.port.NotifyLogRepository;
import io.github.wxmc.application.service.AuditService;
import io.github.wxmc.application.service.AuthApplicationService;
import io.github.wxmc.application.service.CallbackApplicationService;
import io.github.wxmc.application.service.CertApplicationService;
import io.github.wxmc.application.service.MaintenanceApplicationService;
import io.github.wxmc.application.service.MerchantApplicationService;
import io.github.wxmc.application.service.MerchantSecretApplicationService;
import io.github.wxmc.application.service.MiniProgramApplicationService;
import io.github.wxmc.application.service.NotifyProcessingService;
import io.github.wxmc.application.service.OrderApplicationService;
import io.github.wxmc.application.service.PaymentStateRecorder;
import io.github.wxmc.application.service.ReconcileApplicationService;
import io.github.wxmc.application.service.RefundApplicationService;
import io.github.wxmc.application.service.ReportApplicationService;
import io.github.wxmc.application.service.StoreApplicationService;
import io.github.wxmc.application.service.UserAdminApplicationService;
import io.github.wxmc.application.support.NotifyTask;
import io.github.wxmc.application.support.NotifyTaskCodec;
import io.github.wxmc.application.support.RiskControlService;
import io.github.wxmc.application.support.TradeNoGenerator;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantStatus;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import io.github.wxmc.domain.merchant.MerchantCert;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 应用层测试的装配夹具：一套内存端口 + 真实的应用服务。
 *
 * <p>刻意<b>不</b>用 mock 框架：这里验的是"用例编排 + 不变量"，
 * 需要的是"端口被真实调用过、且契约语义被忠实实现"，
 * mock 只能证明"代码调了某个方法"，证明不了"钱没多退一次"。</p>
 */
public final class AppFixture {

    /** 2026-12-06 11:00 Asia/Shanghai：工作时间内，风控不会误命中"非工作时间复核"。 */
    public static final Instant DEFAULT_NOW = Instant.parse("2026-12-06T03:00:00Z");

    public final MutableClock clock = new MutableClock(DEFAULT_NOW);
    public final CallLog log = new CallLog();

    public final FakeAuditLogRepository auditRecords = new FakeAuditLogRepository();
    public final FakePaymentOrderRepository orders = new FakePaymentOrderRepository(log);
    public final FakeRefundOrderRepository refundOrders = new FakeRefundOrderRepository(log);
    public final FakeMerchantRepository merchants = new FakeMerchantRepository(log);
    public final FakeStoreRepository stores = new FakeStoreRepository(log);
    public final FakeMerchantCertRepository certs = new FakeMerchantCertRepository(log);
    public final FakeMerchantSecretRepository merchantSecrets = new FakeMerchantSecretRepository(log);
    public final FakeChannel channel = new FakeChannel(log);
    public final FakeChannelRegistry channels = new FakeChannelRegistry(channel);
    public final FakeSecretCipher cipher = new FakeSecretCipher();
    public final FakeNotifyLogRepository notifyLogs = new FakeNotifyLogRepository(log);
    public final EventQueueFake queue = new EventQueueFake();
    public final EventQueueFake.Idempotency idempotencyStore = new EventQueueFake.Idempotency();
    public final FakeLiveMetricsCache liveMetrics = new FakeLiveMetricsCache();
    public final FakeReconcileRepository reconcile = new FakeReconcileRepository(log);
    public final FakeReconcileRepository.Storage billStorage = new FakeReconcileRepository.Storage();
    public final FakeReportDailyRepository reportDaily = new FakeReportDailyRepository(log);
    public final FakeUserRepository users = new FakeUserRepository();
    public final AuthFakes.Sessions sessions = new AuthFakes.Sessions(clock);
    public final FakeLoginAttemptStore attempts = new FakeLoginAttemptStore(clock);
    public final AuthFakes.Hasher hasher = new AuthFakes.Hasher();
    public final AuthFakes.Totp totp = new AuthFakes.Totp();
    public final AuthFakes.TokenIssuerFake tokenIssuer = new AuthFakes.TokenIssuerFake(clock);
    public final MiniProgramFakes.Session mpSession = new MiniProgramFakes.Session();
    public final MiniProgramFakes.Token mpToken = new MiniProgramFakes.Token(clock);
    public final MiniProgramFakes.MpUsers mpUsers = new MiniProgramFakes.MpUsers();
    public final MiniProgramFakes.PayParams payParams = new MiniProgramFakes.PayParams();
    public final MiniProgramFakes.NotifyUrl notifyUrls = new MiniProgramFakes.NotifyUrl();

    public final TransactionTemplate tx = FakeTransactionManager.template();
    public final ObjectMapper objectMapper = new ObjectMapper();
    public final NotifyTaskCodec codec = new NotifyTaskCodec(objectMapper);
    public final AuditService audit = new AuditService(auditRecords, objectMapper);
    public final TradeNoGenerator tradeNos = new TradeNoGenerator();
    public final RiskControlService risk = new RiskControlService(refundOrders);
    public final PaymentStateRecorder recorder = new PaymentStateRecorder(orders, audit, liveMetrics, tx, clock);

    public final MerchantApplicationService merchantService =
        new MerchantApplicationService(merchants, certs, audit, tx, clock);
    public final StoreApplicationService storeService =
        new StoreApplicationService(stores, merchants, audit, tx, clock);
    public final OrderApplicationService orderService = new OrderApplicationService(orders, refundOrders,
        merchantService, channels, audit, recorder, tx, clock, orderNumbers());
    public final RefundApplicationService refundService = new RefundApplicationService(refundOrders, orders,
        merchantService, channels, risk, audit, recorder, tx, clock, tradeNos);
    public final CallbackApplicationService callbackService = new CallbackApplicationService(merchants, certs,
        channels, notifyLogs, queue, codec, clock);
    public final NotifyProcessingService notifyService = new NotifyProcessingService(notifyLogs, orders,
        refundOrders, refundService, recorder, codec, clock);
    public final ReconcileApplicationService reconcileService = new ReconcileApplicationService(reconcile,
        merchantService, channels, billStorage, orders, refundOrders, orderService, refundService, recorder, audit,
        tx, clock);
    public final ReportApplicationService reportService = new ReportApplicationService(orders, refundOrders,
        reportDaily, liveMetrics, merchants, certs, reconcile, tx, clock);
    public final AuthApplicationService authService = new AuthApplicationService(users, sessions, attempts, hasher,
        totp, tokenIssuer, cipher, audit, clock);
    public final UserAdminApplicationService userAdminService =
        new UserAdminApplicationService(users, sessions, hasher, audit, clock);
    public final CertApplicationService certService = new CertApplicationService(certs, merchants, cipher, audit,
        tx, clock);
    public final MerchantSecretApplicationService secretService = new MerchantSecretApplicationService(merchants,
        merchantSecrets, cipher, audit, tx, clock);
    public final MaintenanceApplicationService maintenanceService = new MaintenanceApplicationService(orders,
        merchantService, orderService, refundService, certService, reconcileService, reportService, notifyService,
        callbackService, audit, queue, clock);
    public final MiniProgramApplicationService miniProgramService = new MiniProgramApplicationService(merchants,
        stores, mpUsers, mpSession, mpToken, payParams, orderService, orders, notifyUrls, clock);

    private final AtomicLong orderNoSequence = new AtomicLong();

    /** 单号生成器：确定性序号，断言里直接引用返回的 outTradeNo 即可。 */
    private OrderApplicationService.TradeNoHolder orderNumbers() {
        return now -> "WXMC" + String.format("%014d", orderNoSequence.incrementAndGet());
    }

    // ------------------------------------------------------------------
    // 领域对象构造助手
    // ------------------------------------------------------------------

    /** 一张可下单的正常商户（NORMAL 类型，无需 sub_appid 绑定）。 */
    public static Merchant activeMerchant(long id) {
        return Merchant.builder()
            .id(id)
            .merchantNo("MCH" + String.format("%09d", id))
            .name("测试商户-" + id)
            .type(io.github.wxmc.domain.merchant.MerchantType.NORMAL)
            .appId("wx" + String.format("%016d", id))
            .feeRateBp(60)
            .status(MerchantStatus.ACTIVE)
            .createdAt(DEFAULT_NOW)
            .build();
    }

    public static Merchant pendingMerchant(long id) {
        return Merchant.builder()
            .id(id)
            .merchantNo("MCH" + String.format("%09d", id))
            .name("待启用商户-" + id)
            .type(io.github.wxmc.domain.merchant.MerchantType.NORMAL)
            .appId("wx" + String.format("%016d", id))
            .feeRateBp(60)
            .status(MerchantStatus.PENDING)
            .createdAt(DEFAULT_NOW)
            .build();
    }

    public static Merchant disabledMerchant(long id) {
        return Merchant.builder()
            .id(id)
            .merchantNo("MCH" + String.format("%09d", id))
            .name("停用商户-" + id)
            .type(io.github.wxmc.domain.merchant.MerchantType.NORMAL)
            .appId("wx" + String.format("%016d", id))
            .feeRateBp(60)
            .status(MerchantStatus.DISABLED)
            .createdAt(DEFAULT_NOW)
            .build();
    }

    /** 已收款的订单（状态 PAID，已记录渠道单号与支付时间）。 */
    public static PaymentOrder paidOrder(long id, String outTradeNo, long merchantId, long amountCents) {
        return PaymentOrder.builder()
            .id(id)
            .outTradeNo(outTradeNo)
            .merchantId(merchantId)
            .appId("wx" + String.format("%016d", merchantId))
            .channel(ChannelType.WECHAT_PAY)
            .payMethod(PayMethod.JSAPI)
            .amount(Money.ofCents(amountCents))
            .paidAmount(Money.ofCents(amountCents))
            .feeRateBp(60)
            .description("测试订单")
            .payerOpenId("oOpenId-" + outTradeNo)
            .transactionId("42000" + outTradeNo.substring(Math.max(0, outTradeNo.length() - 8)))
            .status(io.github.wxmc.domain.order.OrderStatus.PAID)
            .paidAt(DEFAULT_NOW)
            .createdAt(DEFAULT_NOW)
            .expireAt(DEFAULT_NOW.plusSeconds(7200))
            .build();
    }

    /** 等待支付的订单（PAYING）。 */
    public static PaymentOrder payingOrder(long id, String outTradeNo, long merchantId, long amountCents) {
        return PaymentOrder.builder()
            .id(id)
            .outTradeNo(outTradeNo)
            .merchantId(merchantId)
            .appId("wx" + String.format("%016d", merchantId))
            .channel(ChannelType.WECHAT_PAY)
            .payMethod(PayMethod.JSAPI)
            .amount(Money.ofCents(amountCents))
            .feeRateBp(60)
            .description("测试订单")
            .payerOpenId("oOpenId-" + outTradeNo)
            .status(io.github.wxmc.domain.order.OrderStatus.PAYING)
            .prepayId("prepay-seeded")
            .createdAt(DEFAULT_NOW)
            .expireAt(DEFAULT_NOW.plusSeconds(7200))
            .build();
    }

    /** 把一张已存在的订单放进仓储（用于"退款/关单"这类需要前置状态的用例）。 */
    public PaymentOrder seed(PaymentOrder order) {
        orders.insert(order);
        return orders.findByOutTradeNo(order.outTradeNo()).orElseThrow();
    }

    /** 一张已完成支付的订单，并给商户登记为 ACTIVE。 */
    public PaymentOrder seedPaidOrder(String outTradeNo, long merchantId, long amountCents) {
        if (merchants.findById(merchantId).isEmpty()) {
            merchants.seed(activeMerchant(merchantId));
        }
        return seed(paidOrder(1L, outTradeNo, merchantId, amountCents));
    }

    public static SealedSecret sealed(String plaintext) {
        return new FakeSecretCipher().seal(plaintext);
    }

    /** 给商户登记一张有效的 API 证书（回调验签与启用的前置条件）。 */
    public MerchantCert seedActiveCert(long merchantId) {
        MerchantCert cert = MerchantCert.builder()
            .id(merchantId)
            .merchantId(merchantId)
            .serialNo("SERIAL-" + merchantId)
            .privateKeySecret(sealed("-----BEGIN PRIVATE KEY-----\nMIIB\n-----END PRIVATE KEY-----"))
            .notBefore(clock.instant().minus(Duration.ofDays(1)))
            .notAfter(clock.instant().plus(Duration.ofDays(365)))
            .createdAt(clock.instant())
            .status(MerchantCert.CertStatus.ACTIVE)
            .build();
        certs.insert(cert);
        return cert;
    }

    /** 处于"退款在途"的订单（REFUNDING），用于验证三态回写。 */
    public static PaymentOrder refundingOrder(long id, String outTradeNo, long merchantId, long amountCents,
                                              long refundedCents) {
        return PaymentOrder.builder()
            .id(id)
            .outTradeNo(outTradeNo)
            .merchantId(merchantId)
            .appId("wx" + String.format("%016d", merchantId))
            .channel(ChannelType.WECHAT_PAY)
            .payMethod(PayMethod.JSAPI)
            .amount(Money.ofCents(amountCents))
            .paidAmount(Money.ofCents(amountCents))
            .refundedAmount(Money.ofCents(refundedCents))
            .feeRateBp(60)
            .description("在途退款订单")
            .transactionId("42000" + outTradeNo.substring(Math.max(0, outTradeNo.length() - 8)))
            .status(io.github.wxmc.domain.order.OrderStatus.REFUNDING)
            .paidAt(DEFAULT_NOW)
            .createdAt(DEFAULT_NOW)
            .expireAt(DEFAULT_NOW.plusSeconds(7200))
            .build();
    }

    /** 直接落一张退款单（用于"在途扣减/风控计数"这类需要前置数据的用例）。 */
    public RefundOrder seedRefund(long paymentOrderId, String outTradeNo, String outRefundNo, long amountCents,
                                  RefundStatus status, String operatorId, boolean requiresApproval) {
        RefundOrder refund = RefundOrder.builder()
            .outRefundNo(outRefundNo)
            .paymentOrderId(paymentOrderId)
            .outTradeNo(outTradeNo)
            .amount(Money.ofCents(amountCents))
            .reason("测试退款")
            .operatorId(operatorId)
            .requiresApproval(requiresApproval)
            .status(status)
            .createdAt(clock.instant())
            .finishedAt(status.isTerminal() ? clock.instant() : null)
            .build();
        refundOrders.insert(refund);
        return refundOrders.findByOutRefundNo(outRefundNo).orElseThrow();
    }

    /** 直接落一条待处理回调（PENDING），返回 notify_log 主键。 */
    public long seedNotifyTask(NotifyTask task, String dedupKey) {
        NotifyLogRepository.NotifyLogRecord record = new NotifyLogRepository.NotifyLogRecord(0L, "trace-notify",
            0L, dedupKey, task.eventType(), task.outTradeNo(), task.transactionId(), "signature",
            "{\"cipher\":\"...\"}", codec.encode(task, "{\"out_trade_no\":\"" + task.outTradeNo() + "\"}"),
            true, "PENDING", 0, 5L, clock.instant(), null);
        return notifyLogs.insertIfAbsent(record).orElseThrow();
    }

    public final io.github.wxmc.application.dto.AuditContext systemContext(String traceId) {
        return io.github.wxmc.application.dto.AuditContext.system(traceId);
    }

    /** 状态流水的来源，便于断言"这次变更是谁触发的"（企划书 13.6）。 */
    public static OrderSource manual() {
        return OrderSource.MANUAL;
    }
}
