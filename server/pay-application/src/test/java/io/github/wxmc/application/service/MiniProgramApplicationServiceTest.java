package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.MpLoginResult;
import io.github.wxmc.application.dto.MpPrepayResult;
import io.github.wxmc.application.dto.PrecheckResult;
import io.github.wxmc.application.fake.MiniProgramFakes;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantStatus;
import io.github.wxmc.domain.merchant.MerchantType;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.store.Store;
import io.github.wxmc.domain.store.StoreStatus;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 小程序端接入用例（企划书 10.2 / 10.7 / 10.8）。
 *
 * <p>这一层最重要的三条：openid 是 per-appid 的、预检把错误前置、
 * 查单只允许查自己的单（横向越权会让你能枚举别人的订单）。</p>
 */
class MiniProgramApplicationServiceTest {

    private static final long MERCHANT_ID = 88L;
    private static final String APP_ID = "wxapp1234567890ab";
    private static final String OPENID = "oOpenIdABCDEFGH1234";

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID));
    }

    private MiniProgramApplicationService.MpClaimsHolder claims(String openid) {
        return new MiniProgramApplicationService.MpClaimsHolder(1L, APP_ID, openid);
    }

    @Test
    @DisplayName("登录：code 换 openid 后按 (appid, openid) 幂等建用户，同 code 重复登录不产生新用户")
    void loginIsIdempotentPerAppIdOpenId() {
        MpLoginResult first = fixture.miniProgramService.login(APP_ID, "code-1");
        MpLoginResult second = fixture.miniProgramService.login(APP_ID, "code-2");

        assertThat(first.token()).isNotBlank();
        assertThat(first.expiresInSeconds()).isEqualTo(7200L);
        assertThat(first.appId()).isEqualTo(APP_ID);
        assertThat(first.businessIdentity()).startsWith("mp-");
        assertThat(first.businessIdentity()).as("前端只认业务身份，不认裸 openid").doesNotContain(OPENID);
        assertThat(second.businessIdentity()).isEqualTo(first.businessIdentity());
        assertThat(fixture.mpUsers.size()).isEqualTo(1);
        assertThat(fixture.mpUsers.insertCount).isEqualTo(1);
        assertThat(fixture.mpUsers.updateCount).isEqualTo(1);
        assertThat(fixture.mpSession.next.sessionKey()).isNotNull();
    }

    @Test
    @DisplayName("登录参数校验：缺 appid / 缺 code 一律 10001；code 失效按渠道错误向上抛")
    void loginRejectsMissingParameters() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.miniProgramService.login(" ", "code"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.miniProgramService.login(APP_ID, null));

        fixture.mpSession.error = fixture.mpSession.invalidCode();
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.miniProgramService.login(APP_ID, "used-code"));
    }

    @Test
    @DisplayName("不同 appid 下的同一用户在系统里是两个身份（openid 不跨小程序通用）")
    void openIdIsIsolatedPerAppId() {
        fixture.miniProgramService.login(APP_ID, "code-1");
        fixture.mpSession.next = new MiniProgramFakes.Session.SessionResult("wxother", "o-other-openid",
            null, "sk-2");

        MpLoginResult other = fixture.miniProgramService.login("wxother", "code-3");

        assertThat(other.businessIdentity()).isNotEqualTo("mp-" + APP_ID);
        assertThat(fixture.mpUsers.size()).as("(appid, openid) 才是唯一锚点").isEqualTo(2);
    }

    @Test
    @DisplayName("预检：停用商户 / 未绑定 sub_appid / 金额非法都要在点支付前被拒绝")
    void precheckRejectsUnpayableCases() {
        fixture.merchants.seed(AppFixture.disabledMerchant(89L));
        fixture.merchants.seed(Merchant.builder().id(90L).merchantNo("MCHSUB000090").name("未绑定特约")
            .type(MerchantType.SUB_MERCHANT).parentMerchantId(MERCHANT_ID).appId("wxsub00000000090")
            .feeRateBp(60).status(MerchantStatus.PENDING).createdAt(AppFixture.DEFAULT_NOW).build());

        PrecheckResult ok = fixture.miniProgramService.precheck(MERCHANT_ID, 5L, 10_000L);
        assertThat(ok.payable()).isTrue();
        assertThat(ok.maxAmountCents()).isEqualTo(Money.MAX_TRANSACTION_CENTS);

        assertThat(fixture.miniProgramService.precheck(404L, null, 100L).reasons())
            .anyMatch(reason -> reason.contains("商户不存在"));
        assertThat(fixture.miniProgramService.precheck(89L, null, 100L).reasons())
            .anyMatch(reason -> reason.contains("DISABLED"));
        assertThat(fixture.miniProgramService.precheck(90L, null, 100L).reasons())
            .anyMatch(reason -> reason.contains("sub_appid"));
        assertThat(fixture.miniProgramService.precheck(MERCHANT_ID, null, 0L).reasons())
            .anyMatch(reason -> reason.contains("金额必须大于 0"));
        assertThat(fixture.miniProgramService.precheck(MERCHANT_ID, null, Money.MAX_TRANSACTION_CENTS + 1).reasons())
            .anyMatch(reason -> reason.contains("上限"));
    }

    @Test
    @DisplayName("下单：prepay + payParams 一次给全，回调地址由服务端决定（不接受前端传）")
    void createOrderReturnsPayParams() {
        MpPrepayResult result = fixture.miniProgramService.createOrder(APP_ID,
            new MiniProgramApplicationService.MpOrderCommand(MERCHANT_ID, 5L, 10_000L, "招牌拿铁 x2", "attach"),
            claims(OPENID), "trace-mp", "10.0.0.9");

        assertThat(result.outTradeNo()).startsWith("WXMC");
        assertThat(result.status()).isEqualTo("PAYING");
        assertThat(result.payParams()).containsKeys("appId", "timeStamp", "nonceStr", "package", "signType",
            "paySign");
        assertThat(result.payParams().get("package")).isEqualTo("prepay_id=prepay-1");
        assertThat(fixture.payParams.lastPrepayId).isEqualTo("prepay-1");
        assertThat(fixture.channel.prepayCommands.get(0).notifyUrl())
            .isEqualTo("https://pay.example.com/api/v1/notify/wechat/" + MERCHANT_ID);
        assertThat(fixture.channel.prepayCommands.get(0).payerOpenId()).isEqualTo(OPENID);
        assertThat(result.expireAtEpochSecond()).isPositive();

        PaymentOrder stored = fixture.orders.stored(result.outTradeNo()).orElseThrow();
        assertThat(stored.merchantId()).isEqualTo(MERCHANT_ID);
        assertThat(stored.appId()).isEqualTo(APP_ID);
    }

    @Test
    @DisplayName("下单前预检不通过：直接 20002，绝不生成“付不了”的脏单")
    void createOrderRejectsUnpayableMerchant() {
        fixture.merchants.seed(AppFixture.disabledMerchant(89L));

        TestErrors.assertCode(ErrorCodes.MERCHANT_DISABLED, () -> fixture.miniProgramService.createOrder(APP_ID,
            new MiniProgramApplicationService.MpOrderCommand(89L, null, 10_000L, "拿铁", null), claims(OPENID),
            "trace-mp", "10.0.0.9"));

        assertThat(fixture.orders.size()).isZero();
        assertThat(fixture.channel.prepayCalls).isZero();
    }

    @Test
    @DisplayName("查单：只允许查自己的单，别人的单一律 30001（不暴露“存在但不属于你”）")
    void orderStatusOnlyAllowsOwnOrders() {
        PaymentOrder paid = PaymentOrder.builder()
            .id(1L).outTradeNo("WXMC0000000301").merchantId(MERCHANT_ID).appId(APP_ID)
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(10_000L)).paidAmount(Money.ofCents(10_000L)).feeRateBp(60)
            .payerOpenId(OPENID).transactionId("42000301").status(io.github.wxmc.domain.order.OrderStatus.PAID)
            .paidAt(AppFixture.DEFAULT_NOW).createdAt(AppFixture.DEFAULT_NOW)
            .expireAt(AppFixture.DEFAULT_NOW.plusSeconds(7200)).build();
        fixture.seed(paid);

        var mine = fixture.miniProgramService.orderStatus("WXMC0000000301", claims(OPENID));
        assertThat(mine.outTradeNo()).isEqualTo(paid.outTradeNo());
        assertThat(mine.status()).isEqualTo("PAID");
        assertThat(mine.paidAmountCents()).isEqualTo(10_000L);
        assertThat(mine.terminal()).isFalse();

        TestErrors.assertCode(ErrorCodes.ORDER_NOT_FOUND,
            () -> fixture.miniProgramService.orderStatus("WXMC0000000301", claims("oSomeoneElse")));
        TestErrors.assertCode(ErrorCodes.ORDER_NOT_FOUND,
            () -> fixture.miniProgramService.orderStatus("WXMC_NOT_EXIST", claims(OPENID)));
    }

    @Test
    @DisplayName("门店列表：只有可收款商户才给门店，停用商户返回空列表")
    void storesOnlyForActiveMerchant() {
        assertThat(fixture.miniProgramService.stores(MERCHANT_ID)).hasSize(1);
        assertThat(fixture.miniProgramService.stores(MERCHANT_ID).get(0).merchantNo())
            .isEqualTo("MCH000000088");

        fixture.merchants.seed(AppFixture.disabledMerchant(89L));
        assertThat(fixture.miniProgramService.stores(89L)).isEmpty();
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND, () -> fixture.miniProgramService.stores(404L));
    }

    @Test
    @DisplayName("门店列表：商户配了门店后按门店维度返回（storeId/storeName/storeCode 可用，停用店不出现）")
    void storesReturnRealStoresWhenConfigured() {
        fixture.stores.seed(
            Store.builder().id(501L).merchantId(MERCHANT_ID).storeCode("SJ0001")
                .storeName("上海静安店").createdAt(fixture.clock.instant()).build(),
            Store.builder().id(502L).merchantId(MERCHANT_ID).storeCode("SJ0002")
                .storeName("已停用门店").status(StoreStatus.DISABLED)
                .createdAt(fixture.clock.instant()).build());

        List<MiniProgramApplicationService.StoreView> views = fixture.miniProgramService.stores(MERCHANT_ID);

        assertThat(views).hasSize(1);
        assertThat(views.get(0).storeId()).isEqualTo(501L);
        assertThat(views.get(0).storeName()).isEqualTo("上海静安店");
        assertThat(views.get(0).storeCode()).isEqualTo("SJ0001");
        assertThat(views.get(0).merchantName()).isEqualTo("测试商户-88");
    }
}
