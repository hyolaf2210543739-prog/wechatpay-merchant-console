package io.github.wxmc.adapter.persistence.support;

import io.github.wxmc.adapter.persistence.crypto.EnvelopeCipher;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.audit.AuditResult;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantCert;
import io.github.wxmc.domain.merchant.MerchantStatus;
import io.github.wxmc.domain.merchant.MerchantType;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillType;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 测试夹具：把"构造一个合法聚合"的样板代码收敛在一处。
 *
 * <p>领域对象都带不变式校验（金额上限、单号格式、终态必须有时间……），
 * 每个用例手写 builder 既啰嗦又容易写出"非法但恰好能过"的数据。
 * 这里只提供合法的最小构造，用例再按需改一两个字段。</p>
 */
public final class TestFixtures {

    /** 固定时钟：让 created_at/updated_at 可断言，也避免午夜边界把用例跑成偶发失败。 */
    public static final Instant NOW = Instant.parse("2026-12-06T04:00:00Z");

    public static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    public static final String KEK_V1 = kekMaterial((byte) 1);
    public static final String KEK_V2 = kekMaterial((byte) 2);

    private TestFixtures() {
    }

    /** 32 字节 KEK 的 Base64 文本（与 {@code openssl rand -base64 32} 产物格式一致）。 */
    public static String kekMaterial(byte seed) {
        byte[] material = new byte[32];
        for (int i = 0; i < material.length; i++) {
            material[i] = (byte) (seed + i);
        }
        return Base64.getEncoder().encodeToString(material);
    }

    public static EnvelopeCipher cipher() {
        return EnvelopeCipher.fromVariables(Map.of("WXMC_KEK_BASE64", KEK_V1));
    }

    public static SealedSecret sealed(String plaintext) {
        return cipher().seal(plaintext);
    }

    // ------------------------------------------------------------------
    // 支付单
    // ------------------------------------------------------------------

    public static PaymentOrder.Builder order(String outTradeNo, long merchantId, long amountCents) {
        return PaymentOrder.builder()
            .outTradeNo(outTradeNo)
            .merchantId(merchantId)
            .storeId(null)
            .appId("wx0000000000000001")
            .channel(ChannelType.WECHAT_PAY)
            .payMethod(PayMethod.JSAPI)
            .amount(Money.ofAmount(amountCents))
            .feeRateBp(60)
            .description("测试订单")
            .payerOpenId("openid-" + outTradeNo)
            .createdAt(NOW)
            .expireAt(NOW.plus(Duration.ofMinutes(30)));
    }

    public static PaymentOrder newOrder(String outTradeNo, long merchantId, long amountCents) {
        return order(outTradeNo, merchantId, amountCents).build();
    }

    /** 已支付状态（PAID），带渠道单号与支付时间，满足领域不变式。 */
    public static PaymentOrder paidOrder(String outTradeNo, long merchantId, long amountCents) {
        PaymentOrder order = newOrder(outTradeNo, merchantId, amountCents);
        order.markPaid(Money.ofCents(amountCents), "4200" + outTradeNo, OrderSource.CALLBACK, NOW);
        return order;
    }

    // ------------------------------------------------------------------
    // 商户与证书
    // ------------------------------------------------------------------

    public static Merchant.Builder merchant(String merchantNo) {
        return Merchant.builder()
            .merchantNo(merchantNo)
            .name("测试商户-" + merchantNo)
            .type(MerchantType.NORMAL)
            .appId("wx0000000000000001")
            .feeRateBp(60)
            .contactName("张三")
            .createdAt(NOW)
            .updatedAt(NOW);
    }

    public static Merchant pendingMerchant(String merchantNo) {
        return merchant(merchantNo).build();
    }

    public static Merchant.Builder subMerchant(String merchantNo, long parentId) {
        return merchant(merchantNo)
            .type(MerchantType.SUB_MERCHANT)
            .parentMerchantId(parentId)
            .subAppId("wx0000000000000002")
            .subAppIdBound(true);
    }

    public static MerchantCert cert(long merchantId, String serialNo) {
        return MerchantCert.builder()
            .merchantId(merchantId)
            .serialNo(serialNo)
            .privateKeySecret(sealed("private-key-of-" + serialNo))
            .notBefore(NOW.minus(Duration.ofDays(1)))
            .notAfter(NOW.plus(Duration.ofDays(364)))
            .status(MerchantCert.CertStatus.ACTIVE)
            .createdAt(NOW)
            .build();
    }

    // ------------------------------------------------------------------
    // 退款单
    // ------------------------------------------------------------------

    public static RefundOrder.Builder refund(String outRefundNo, PaymentOrder order, long amountCents) {
        return RefundOrder.builder()
            .outRefundNo(outRefundNo)
            .paymentOrderId(order.id())
            .outTradeNo(order.outTradeNo())
            .amount(Money.ofCents(amountCents))
            .reason("用户申请退款")
            .operatorId("user-1")
            .createdAt(NOW)
            .status(io.github.wxmc.domain.refund.RefundStatus.CREATED);
    }

    // ------------------------------------------------------------------
    // 审计
    // ------------------------------------------------------------------

    public static io.github.wxmc.application.port.AuditLogRepository.AuditAppendix audit(
        String actorId, AuditAction action, Instant at) {
        return new io.github.wxmc.application.port.AuditLogRepository.AuditAppendix(
            "trace-" + actorId + "-" + at.toEpochMilli(),
            AuditRecord.ActorType.USER,
            actorId,
            action,
            "PAYMENT_ORDER",
            "OT20261206000001",
            "{\"status\":\"CREATED\"}",
            "{\"status\":\"PAID\"}",
            "10.0.0.1",
            "JUnit",
            AuditResult.SUCCESS,
            at);
    }

    // ------------------------------------------------------------------
    // 报表 / 对账
    // ------------------------------------------------------------------

    public static io.github.wxmc.domain.report.DailyAggregate daily(String merchantId, Long storeId, String date,
                                                                    long transaction, long refund, long fee,
                                                                    long orderCount, long refundCount) {
        return new io.github.wxmc.domain.report.DailyAggregate(merchantId, storeId, date,
            Money.ofCents(transaction), Money.ofCents(refund), Money.ofCents(fee), orderCount, refundCount);
    }

    public static BillRow billRow(int lineNo, String outTradeNo, long amountCents, long feeCents) {
        return new BillRow(lineNo, BillType.TRADE, outTradeNo, null, "4200" + outTradeNo,
            Money.ofCents(amountCents), Money.ZERO, Money.ofCents(feeCents), "SUCCESS", "2026-12-05 10:00:00");
    }

    // ------------------------------------------------------------------
    // 用户
    // ------------------------------------------------------------------

    public static io.github.wxmc.application.port.UserRepository.UserAccount user(String username, String... roles) {
        return new io.github.wxmc.application.port.UserRepository.UserAccount(
            0L, username, "显示名-" + username, "$2a$12$abcdefghijklmnopqrstuv",
            io.github.wxmc.application.port.UserRepository.UserAccount.STATUS_ACTIVE,
            false, null, Set.<Permission>of(), DataScope.none(), true, 0, null, null,
            List.of(roles), NOW);
    }
}
