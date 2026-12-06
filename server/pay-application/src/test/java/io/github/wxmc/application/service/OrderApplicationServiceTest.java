package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.CreateOrderCommand;
import io.github.wxmc.application.dto.OrderSearchQuery;
import io.github.wxmc.application.dto.OrderView;
import io.github.wxmc.application.dto.PrepayView;
import io.github.wxmc.application.fake.FakeChannel;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.channel.TradeState;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStateTransition;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 订单中心用例的规则护栏。
 *
 * <p>核心不变式只有一条，但它决定了会不会出现"钱扣了、单丢了"：
 * <b>先落本地单，再请求渠道</b>（企划书 5.3 第 3 条）。</p>
 */
class OrderApplicationServiceTest {

    private static final long MERCHANT_ID = 88L;
    private static final AuditContext CONTEXT = AuditContext.system("trace-order");

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID));
    }

    private CreateOrderCommand command(long amountCents, PayMethod method, String openId) {
        return new CreateOrderCommand(MERCHANT_ID, 5L, null, null, amountCents, method, "招牌拿铁 x2", openId,
            "attach-1", "https://pay.example.com/notify");
    }

    private PrepayView create(long amountCents) {
        return fixture.orderService.createOrder(command(amountCents, PayMethod.JSAPI, "oOpenIdABCDEFGH1234"), DataScope.all(),
            CONTEXT);
    }

    @Test
    @DisplayName("建单成功：本地事务先落单（CREATED）再调渠道，成功后状态 PAYING 且 prepay_id 落库")
    void createOrderPersistsLocallyBeforeChannelCall() {
        PrepayView view = create(10_000L);

        assertThat(fixture.log.happenedBefore("order.insert", "channel.prepay"))
            .as("必须先本地落单、再请求微信（企划书 5.3 第 3 条）").isTrue();
        assertThat(view.status()).isEqualTo(OrderStatus.PAYING);
        assertThat(view.prepayId()).isEqualTo("prepay-1");
        assertThat(view.codeUrl()).isEqualTo("weixin://wxpay/prepay-1");

        PaymentOrder stored = fixture.orders.stored(view.outTradeNo()).orElseThrow();
        assertThat(stored.status()).isEqualTo(OrderStatus.PAYING);
        assertThat(stored.prepayId()).isEqualTo("prepay-1");
        assertThat(stored.amount().cents()).isEqualTo(10_000L);
        assertThat(stored.merchantId()).isEqualTo(MERCHANT_ID);
        assertThat(stored.feeAmount().cents()).as("手续费按费率快照计算").isEqualTo(60L);

        List<OrderStateTransition> logs = fixture.orders.findStateLogs(stored.id());
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).source()).as("来源必须可溯源（企划书 13.6）").isEqualTo(OrderSource.QUERY);
        assertThat(fixture.auditRecords.records()).isNotEmpty();
    }

    @Test
    @DisplayName("渠道可重试异常：本地单保持 CREATED 且返回“稍后重试”，绝不把单丢掉")
    void retryableChannelFailureKeepsOrderCreated() {
        fixture.channel.prepayError = FakeChannel.retryableError();

        PrepayView view = create(10_000L);

        assertThat(view.prepayId()).isNull();
        assertThat(view.status()).isEqualTo(OrderStatus.CREATED);
        assertThat(view.message()).contains("稍后");
        assertThat(view.outTradeNo()).isNotBlank();

        PaymentOrder stored = fixture.orders.stored(view.outTradeNo()).orElseThrow();
        assertThat(stored.status()).isEqualTo(OrderStatus.CREATED);
        assertThat(stored.prepayId()).isNull();
        assertThat(fixture.log.count("order.update")).as("可重试失败不应产生状态迁移").isZero();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.result() == io.github.wxmc.domain.audit.AuditResult.FAIL);
    }

    @Test
    @DisplayName("渠道不可重试异常：订单转 PAY_FAILED 并抛 30006")
    void fatalChannelFailureMarksOrderPayFailed() {
        fixture.channel.prepayError = FakeChannel.fatalError();

        TestErrors.assertCode(ErrorCodes.ORDER_CHANNEL_ERROR, () -> create(10_000L));

        PaymentOrder order = fixture.orders.search(new io.github.wxmc.application.port.PaymentOrderRepository
            .OrderQuery(true, List.of(), List.of(), List.of(OrderStatus.PAY_FAILED), null, null, null, null, null, 10))
            .items().stream().findFirst().orElseThrow();
        assertThat(order.status()).isEqualTo(OrderStatus.PAY_FAILED);
        assertThat(fixture.orders.findStateLogs(order.id())).hasSize(1);
        assertThat(fixture.orders.findStateLogs(order.id()).get(0).to()).isEqualTo(OrderStatus.PAY_FAILED);
    }

    @Test
    @DisplayName("商户被停用：不许下单，返回 20002")
    void disabledMerchantIsRejected() {
        fixture.merchants.seed(AppFixture.disabledMerchant(99L));

        CreateOrderCommand command = new CreateOrderCommand(99L, null, null, null, 10_000L, PayMethod.JSAPI,
            "拿铁", "oOpenId", null, null);
        TestErrors.assertCode(ErrorCodes.MERCHANT_DISABLED, () -> fixture.orderService.createOrder(command,
            DataScope.all(), CONTEXT));

        assertThat(fixture.log.count("channel.prepay")).as("被拒的请求不得打到渠道").isZero();
        assertThat(fixture.orders.size()).isZero();
    }

    @Test
    @DisplayName("JSAPI 缺 openid：不许下单，返回 10001（否则渠道必报 APPID/MCHID 不匹配）")
    void jsapiWithoutOpenIdIsRejected() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.orderService.createOrder(command(10_000L, PayMethod.JSAPI, "  "), DataScope.all(),
                CONTEXT));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.orderService.createOrder(command(10_000L, PayMethod.JSAPI, null), DataScope.all(),
                CONTEXT));
        assertThat(fixture.log.count("channel.prepay")).isZero();
    }

    @Test
    @DisplayName("金额为 0 或超上限：一律 30004，绝不生成“付不了”的脏单")
    void zeroOrOverLimitAmountIsRejected() {
        TestErrors.assertCode(ErrorCodes.ORDER_AMOUNT_INVALID,
            () -> fixture.orderService.createOrder(command(0L, PayMethod.JSAPI, "oOpenIdABCDEFGH1234"), DataScope.all(),
                CONTEXT));
        TestErrors.assertCode(ErrorCodes.ORDER_AMOUNT_INVALID, () -> fixture.orderService.createOrder(
            command(100_000_001L, PayMethod.JSAPI, "oOpenIdABCDEFGH1234"), DataScope.all(), CONTEXT));
        TestErrors.assertCode(ErrorCodes.ORDER_AMOUNT_INVALID, () -> fixture.orderService.createOrder(
            command(-1L, PayMethod.JSAPI, "oOpenIdABCDEFGH1234"), DataScope.all(), CONTEXT));

        assertThat(fixture.orders.size()).as("金额非法的请求不应落库").isZero();
        assertThat(fixture.log.count("channel.prepay")).isZero();
    }

    @Test
    @DisplayName("重新拉起支付：新 prepay_id 必须落库（幂等迁移走内容更新，不追加状态流水）")
    void reprepayPersistsRefreshedPrepayId() {
        PrepayView created = create(10_000L);
        fixture.channel.prepayResult = new io.github.wxmc.domain.channel.PrepayResult("prepay-2",
            "weixin://wxpay/prepay-2", null, "{}");

        PrepayView again = fixture.orderService.reprepay(created.outTradeNo(), DataScope.all(), CONTEXT);

        assertThat(again.prepayId()).isEqualTo("prepay-2");
        assertThat(again.status()).isEqualTo(OrderStatus.PAYING);
        assertThat(fixture.channel.prepayCalls).isEqualTo(2);

        PaymentOrder stored = fixture.orders.stored(created.outTradeNo()).orElseThrow();
        assertThat(stored.prepayId()).as("排查“用户付不了”必须能看到最后一次下发的凭证").isEqualTo("prepay-2");
        assertThat(stored.version()).as("换发凭证也要让版本增长，否则乐观锁写不进去").isEqualTo(2);
        assertThat(fixture.orders.findStateLogs(stored.id())).as("状态没变就不该追加状态流水").hasSize(1);
        assertThat(fixture.log.count("order.update")).as("两次写入：PAYING 迁移 + prepay_id 刷新").isEqualTo(2);
    }

    @Test
    @DisplayName("重新拉起支付：渠道重新下发同一个 prepay_id 时不产生多余写入，也不误报并发冲突")
    void reprepayWithSamePrepayIdDoesNotWriteAgain() {
        PrepayView created = create(10_000L);

        PrepayView again = fixture.orderService.reprepay(created.outTradeNo(), DataScope.all(), CONTEXT);

        assertThat(again.prepayId()).isEqualTo("prepay-1");
        PaymentOrder stored = fixture.orders.stored(created.outTradeNo()).orElseThrow();
        assertThat(stored.version()).as("内容没变就不该涨版本").isEqualTo(1);
        assertThat(fixture.log.count("order.update")).isEqualTo(1);
    }

    @Test
    @DisplayName("下单失败（PAY_FAILED）的订单允许用同一单号重拉支付：状态机现已允许 PAY_FAILED → PAYING")
    void reprepayFromPayFailedIsAllowed() {
        fixture.seed(PaymentOrder.builder()
            .id(41L).outTradeNo("WXMC0000000501").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY).payMethod(PayMethod.JSAPI)
            .amount(io.github.wxmc.domain.money.Money.ofCents(10_000L)).feeRateBp(60)
            .payerOpenId("oOpenIdABCDEFGH1234").status(OrderStatus.PAY_FAILED)
            .createdAt(AppFixture.DEFAULT_NOW).expireAt(AppFixture.DEFAULT_NOW.plusSeconds(7200)).build());

        PrepayView again = fixture.orderService.reprepay("WXMC0000000501", DataScope.all(), CONTEXT);

        assertThat(again.status()).isEqualTo(OrderStatus.PAYING);
        PaymentOrder stored = fixture.orders.stored("WXMC0000000501").orElseThrow();
        assertThat(stored.status()).isEqualTo(OrderStatus.PAYING);
        assertThat(stored.prepayId()).isEqualTo("prepay-1");
        assertThat(fixture.orders.findStateLogs(stored.id())).hasSize(1);
        assertThat(fixture.orders.findStateLogs(stored.id()).get(0).from()).isEqualTo(OrderStatus.PAY_FAILED);
    }

    @Test
    @DisplayName("重新拉起支付：已支付订单被拒绝（30003），过期订单被拒绝（30007）")
    void reprepayRejectsPaidAndExpiredOrders() {
        fixture.seed(AppFixture.paidOrder(7L, "WXMC0000000001", MERCHANT_ID, 10_000L));
        TestErrors.assertCode(ErrorCodes.ORDER_STATE_ILLEGAL,
            () -> fixture.orderService.reprepay("WXMC0000000001", DataScope.all(), CONTEXT));

        PrepayView created = create(10_000L);
        fixture.clock.advance(Duration.ofHours(3));
        TestErrors.assertCode(ErrorCodes.ORDER_CLOSED,
            () -> fixture.orderService.reprepay(created.outTradeNo(), DataScope.all(), CONTEXT));
        assertThat(fixture.channel.prepayCalls).as("被拒的重拉不得到渠道").isEqualTo(1);
    }

    @Test
    @DisplayName("关单：先关渠道再关本地（反过来会留下“本地已关、用户仍能付”的黑洞）")
    void closeCallsChannelBeforeLocalStateChange() {
        PrepayView created = create(10_000L);
        fixture.log.clear();

        OrderView view = fixture.orderService.close(created.outTradeNo(), "用户取消", DataScope.all(), CONTEXT);

        assertThat(fixture.log.happenedBefore("channel.close", "order.update")).isTrue();
        assertThat(view.status()).isEqualTo(OrderStatus.CLOSED);
        assertThat(view.closeReason()).isEqualTo("用户取消");
        assertThat(fixture.orders.stored(created.outTradeNo()).orElseThrow().status())
            .isEqualTo(OrderStatus.CLOSED);
        List<OrderStateTransition> logs = fixture.orders.findStateLogs(view.id());
        assertThat(logs).hasSize(2);
        assertThat(logs.get(1).to()).isEqualTo(OrderStatus.CLOSED);
        assertThat(logs.get(1).source()).as("人工关单必须标 MANUAL（企划书 13.6）").isEqualTo(OrderSource.MANUAL);
    }

    @Test
    @DisplayName("关单遇到渠道“已支付”：先查单入账（PAID）再抛 30005，绝不允许静默关单")
    void closeWhenChannelSaysPaidBooksThePaymentFirst() {
        PrepayView created = create(10_000L);
        fixture.channel.closeError = FakeChannel.fatalError();
        fixture.channel.respondPaid(io.github.wxmc.domain.money.Money.ofCents(10_000L), "4200009999");

        TestErrors.assertCode(ErrorCodes.ORDER_ALREADY_PAID,
            () -> fixture.orderService.close(created.outTradeNo(), "超时", DataScope.all(), CONTEXT));

        PaymentOrder stored = fixture.orders.stored(created.outTradeNo()).orElseThrow();
        assertThat(stored.status()).as("渠道已收款就必须先入账").isEqualTo(OrderStatus.PAID);
        assertThat(stored.transactionId()).isEqualTo("4200009999");
        assertThat(fixture.channel.queryCalls).isEqualTo(1);
        assertThat(fixture.log.count("order.stateLog:PAYING->PAID")).isEqualTo(1);
    }

    @Test
    @DisplayName("关单被渠道拒绝（非“已支付”）：不上本地终态，抛 30006")
    void closeFailureKeepsLocalStateUntouched() {
        PrepayView created = create(10_000L);
        fixture.channel.closeError = FakeChannel.retryableError();

        TestErrors.assertCode(ErrorCodes.ORDER_CHANNEL_ERROR,
            () -> fixture.orderService.close(created.outTradeNo(), "超时", DataScope.all(), CONTEXT));

        assertThat(fixture.orders.stored(created.outTradeNo()).orElseThrow().status())
            .as("渠道没关掉，本地就不能是终态").isEqualTo(OrderStatus.PAYING);
    }

    @Test
    @DisplayName("关单幂等：已是 CLOSED 的订单直接返回，不重复调渠道")
    void closeIsIdempotent() {
        PrepayView created = create(10_000L);
        fixture.orderService.close(created.outTradeNo(), "用户取消", DataScope.all(), CONTEXT);
        int calls = fixture.channel.closeCalls;

        OrderView again = fixture.orderService.close(created.outTradeNo(), "用户取消", DataScope.all(), CONTEXT);

        assertThat(again.status()).isEqualTo(OrderStatus.CLOSED);
        assertThat(fixture.channel.closeCalls).isEqualTo(calls);
    }

    @Test
    @DisplayName("已收款订单不允许关闭（应走退款）：30007")
    void paidOrderCannotBeClosed() {
        fixture.seed(AppFixture.paidOrder(7L, "WXMC0000000002", MERCHANT_ID, 10_000L));

        TestErrors.assertCode(ErrorCodes.ORDER_CLOSED,
            () -> fixture.orderService.close("WXMC0000000002", "误操作", DataScope.all(), CONTEXT));
        assertThat(fixture.channel.closeCalls).isZero();
    }

    @Test
    @DisplayName("主动查单：渠道 SUCCESS 则入账 PAID，渠道终态未支付则只留审计不改状态")
    void syncFromChannelAppliesQueryResult() {
        PrepayView created = create(10_000L);
        fixture.channel.queryResult = new io.github.wxmc.domain.channel.ChannelOrderQuery(created.outTradeNo(),
            "4200008888", io.github.wxmc.domain.money.Money.ofCents(10_000L),
            io.github.wxmc.domain.money.Money.ofCents(10_000L), TradeState.SUCCESS, AppFixture.DEFAULT_NOW, "{}");

        OrderView view = fixture.orderService.syncFromChannel(created.outTradeNo(), DataScope.all(), CONTEXT);

        assertThat(view.status()).isEqualTo(OrderStatus.PAID);
        assertThat(view.transactionId()).isEqualTo("4200008888");
        assertThat(fixture.orders.findStateLogs(view.id()).get(0).source()).isEqualTo(OrderSource.QUERY);
    }

    @Test
    @DisplayName("主动查单：渠道 CLOSED 时不擅自关闭本地单（关单必须走显式关单路径）")
    void syncFromChannelDoesNotCloseLocalOrder() {
        PrepayView created = create(10_000L);
        fixture.channel.queryResult = new io.github.wxmc.domain.channel.ChannelOrderQuery(created.outTradeNo(),
            null, io.github.wxmc.domain.money.Money.ofCents(10_000L), null, TradeState.CLOSED, null, "{}");

        OrderView view = fixture.orderService.syncFromChannel(created.outTradeNo(), DataScope.all(), CONTEXT);

        assertThat(view.status()).isEqualTo(OrderStatus.PAYING);
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == io.github.wxmc.domain.audit.AuditAction.ORDER_CLOSE);
    }

    @Test
    @DisplayName("订单详情：openid 必须脱敏，且带出状态流水与退款列表")
    void detailMasksPayerOpenId() {
        PrepayView created = create(10_000L);

        OrderView view = fixture.orderService.detail(created.outTradeNo(), DataScope.all());

        assertThat(view.payerOpenIdMasked()).isEqualTo("oOpenI****1234");
        assertThat(view.refunds()).isEmpty();
        assertThat(view.refundableAmountCents()).as("未付款的订单可退余额为 0").isZero();
        assertThat(view.refundable()).isFalse();
    }

    @Test
    @DisplayName("数据范围：越权访问别人的订单返回 70002，订单不存在返回 30001")
    void dataScopeAndNotFoundAreEnforced() {
        PrepayView created = create(10_000L);
        DataScope otherScope = DataScope.ofMerchants(Set.of(999L));

        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.orderService.detail(created.outTradeNo(), otherScope));
        TestErrors.assertCode(ErrorCodes.ORDER_NOT_FOUND,
            () -> fixture.orderService.detail("WXMC_NOT_EXIST", DataScope.all()));
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND,
            () -> fixture.orderService.createOrder(new CreateOrderCommand(404L, null, null, null, 100L,
                PayMethod.JSAPI, "x", "oOpenId", null, null), DataScope.all(), CONTEXT));
    }

    @Test
    @DisplayName("订单列表：limit 有上限，状态与商户过滤条件必须原样传给仓储")
    void searchClampsLimitAndPassesFilters() {
        create(10_000L);
        create(20_000L);

        CursorPage<OrderView> page = fixture.orderService.search(new OrderSearchQuery(null, null,
            List.of("paying"), null, null, null, null, null, 5_000), DataScope.all());

        assertThat(page.items()).hasSize(2);
        assertThat(page.items()).allMatch(view -> view.status() == OrderStatus.PAYING);

        CursorPage<OrderView> none = fixture.orderService.search(new OrderSearchQuery(null, null,
            List.of("paid"), null, null, null, null, null, 20), DataScope.all());
        assertThat(none.items()).isEmpty();
    }

    @Test
    @DisplayName("建单时商户证书缺失（渠道无法构造）：本地单已落库，异常向上抛，不产生 PAYING 脏状态")
    void channelResolveFailureLeavesOrderInCreated() {
        fixture.channels.failOnResolve = true;

        TestErrors.assertCode(ErrorCodes.CERT_EXPIRED, () -> create(10_000L));

        List<PaymentOrder> orders = fixture.orders.search(
            new io.github.wxmc.application.port.PaymentOrderRepository.OrderQuery(true, List.of(), List.of(),
                List.of(), null, null, null, null, null, 10)).items();
        assertThat(orders).hasSize(1);
        assertThat(orders.get(0).status()).isEqualTo(OrderStatus.CREATED);
    }
}
