package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.dto.CallbackAck;
import io.github.wxmc.application.fake.FakeChannel;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.NotifyEvent;
import io.github.wxmc.domain.channel.TradeState;
import io.github.wxmc.domain.money.Money;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 回调网关的规则护栏 —— 企划书 5.3 第 1 条与 13.4 第二道闸。
 *
 * <p>这一层只允许做四件事（限大小 → 验签解密 → 幂等落库 → 入队），
 * 任何"顺手处理业务"的写法都会让微信的重试等待被业务逻辑拖住。</p>
 */
class CallbackApplicationServiceTest {

    private static final long MERCHANT_ID = 88L;
    private static final String TRACE_ID = "trace-callback-1";

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID));
        fixture.seedActiveCert(MERCHANT_ID);
        fixture.channel.notifyEvent = paymentEvent("TRAN-1");
    }

    private static NotifyEvent paymentEvent(String transactionId) {
        return new NotifyEvent(MERCHANT_ID, "TRANSACTION.SUCCESS:WXMC0000000099:res-1", "TRANSACTION.SUCCESS",
            "res-1", "WXMC0000000099", transactionId, null, TradeState.SUCCESS, Money.ofCents(10_000L), null,
            Money.ofCents(10_000L), "oOpenId", AppFixture.DEFAULT_NOW, "{\"cipher\":\"...\"}",
            "{\"out_trade_no\":\"WXMC0000000099\"}");
    }

    private static Map<String, String> headers() {
        return Map.of("Wechatpay-Signature", "sig-1", "Wechatpay-Serial", "SERIAL-88");
    }

    private static byte[] body(int size) {
        byte[] body = new byte[size];
        byte[] text = "{\"id\":\"res-1\"}".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(text, 0, body, 0, Math.min(text.length, size));
        return body;
    }

    private CallbackAck ingest() {
        return fixture.callbackService.ingest(MERCHANT_ID, headers(), body(64), TRACE_ID);
    }

    @Test
    @DisplayName("首次回调：落 notify_log（PENDING）并立即入队，应答 accepted")
    void firstCallbackIsPersistedAndEnqueued() {
        CallbackAck ack = ingest();

        assertThat(ack.accepted()).isTrue();
        assertThat(ack.code()).isEqualTo("SUCCESS");
        assertThat(fixture.notifyLogs.all()).hasSize(1);
        var record = fixture.notifyLogs.all().get(0);
        assertThat(record.processResult()).isEqualTo("PENDING");
        assertThat(record.signatureValid()).isTrue();
        assertThat(record.dedupKey()).isEqualTo("TRANSACTION.SUCCESS:WXMC0000000099:res-1");
        assertThat(fixture.queue.payloads(CallbackApplicationService.TOPIC_NOTIFY))
            .containsExactly(String.valueOf(record.id()));
    }

    @Test
    @DisplayName("重复回调（dedupKey 已存在）：返回 accepted 且不重复入队（四道闸第二道）")
    void duplicateCallbackIsAcknowledgedWithoutEnqueue() {
        ingest();
        int published = fixture.queue.published().size();

        CallbackAck duplicate = ingest();

        assertThat(duplicate.accepted()).as("必须回 200，否则微信会一直重推").isTrue();
        assertThat(duplicate.reason()).contains("重复");
        assertThat(fixture.notifyLogs.all()).hasSize(1);
        assertThat(fixture.queue.published()).hasSize(published);
        assertThat(fixture.log.count("notify.duplicate")).isEqualTo(1);
    }

    @Test
    @DisplayName("报文超过 64KB：直接拒绝，不进验签也不落库")
    void oversizedBodyIsRejected() {
        CallbackAck ack = fixture.callbackService.ingest(MERCHANT_ID, headers(), body(64 * 1024 + 1), TRACE_ID);

        assertThat(ack.accepted()).isFalse();
        assertThat(ack.message()).contains("64KB");
        assertThat(fixture.channel.parseNotifyCalls).isZero();
        assertThat(fixture.notifyLogs.all()).isEmpty();
        assertThat(fixture.queue.published()).isEmpty();
    }

    @Test
    @DisplayName("报文恰好 64KB：不因大小被拒（边界放行）")
    void exactly64KbBodyIsAccepted() {
        CallbackAck ack = fixture.callbackService.ingest(MERCHANT_ID, headers(), body(64 * 1024), TRACE_ID);

        assertThat(ack.accepted()).isTrue();
        assertThat(fixture.channel.parseNotifyCalls).isEqualTo(1);
    }

    @Test
    @DisplayName("验签失败：拒绝并写 FAIL 日志（任何“宽容处理”都是伪造资金通知的缺口）")
    void signatureFailureIsRejectedAndLogged() {
        fixture.channel.parseNotifyError = new ChannelException("验签不通过", "SIGN_ERROR", false);

        CallbackAck ack = ingest();

        assertThat(ack.accepted()).isFalse();
        assertThat(ack.message()).contains("验签");
        assertThat(fixture.queue.published()).as("验签失败不得入队").isEmpty();
        assertThat(fixture.notifyLogs.all()).hasSize(1);
        var record = fixture.notifyLogs.all().get(0);
        assertThat(record.processResult()).isEqualTo("FAIL");
        assertThat(record.signatureValid()).isFalse();
        assertThat(record.decryptedBody()).isNull();
    }

    @Test
    @DisplayName("未知商户 / 证书未配置：拒绝，且既不落库也不入队")
    void unknownMerchantOrMissingCertIsRejected() {
        CallbackAck unknown = fixture.callbackService.ingest(999L, headers(), body(64), TRACE_ID);
        assertThat(unknown.accepted()).isFalse();
        assertThat(unknown.message()).contains("未知商户");

        fixture.certs.insert(io.github.wxmc.domain.merchant.MerchantCert.builder()
            .id(77L).merchantId(77L).serialNo("SERIAL-77").status(
                io.github.wxmc.domain.merchant.MerchantCert.CertStatus.RETIRED)
            .privateKeySecret(AppFixture.sealed("-----BEGIN PRIVATE KEY-----"))
            .notBefore(AppFixture.DEFAULT_NOW).notAfter(AppFixture.DEFAULT_NOW.plusSeconds(3600))
            .createdAt(AppFixture.DEFAULT_NOW).build());
        fixture.merchants.seed(AppFixture.activeMerchant(77L));
        CallbackAck noCert = fixture.callbackService.ingest(77L, headers(), body(64), TRACE_ID);

        assertThat(noCert.accepted()).isFalse();
        assertThat(noCert.message()).contains("证书");
        assertThat(fixture.notifyLogs.all()).isEmpty();
        assertThat(fixture.queue.published()).isEmpty();
    }

    @Test
    @DisplayName("入队失败不影响应答：日志已在，等待补偿任务补投")
    void enqueueFailureDoesNotFailTheAcknowledgement() {
        fixture.queue.failOnPublish = true;

        CallbackAck ack = ingest();

        assertThat(ack.accepted()).isTrue();
        assertThat(fixture.notifyLogs.all()).hasSize(1);
        assertThat(fixture.queue.published()).isEmpty();

        // 补偿任务把 30 秒前仍未处理成功的回调重新入队
        fixture.clock.advance(Duration.ofMinutes(2));
        fixture.queue.failOnPublish = false;
        int requeued = fixture.callbackService.requeuePending(10);

        assertThat(requeued).isEqualTo(1);
        assertThat(fixture.queue.published()).hasSize(1);
    }

    @Test
    @DisplayName("补投只挑“落库 30 秒以上且仍 PENDING”的回调，避免和正常链路抢同一条")
    void requeueOnlyPicksOldPendingRecords() {
        ingest();
        assertThat(fixture.callbackService.requeuePending(10)).as("刚收到的回调不进补投窗口").isZero();

        fixture.notifyLogs.markProcessed(fixture.notifyLogs.all().get(0).id(), "SUCCESS", fixture.clock.instant());
        fixture.clock.advance(Duration.ofMinutes(5));
        assertThat(fixture.callbackService.requeuePending(10)).as("已处理成功的回调不再补投").isZero();
    }

    @Test
    @DisplayName("fallback 异常构造器保留统一错误码，便于 web 层直接返回")
    void invalidHelperUsesParamInvalidCode() {
        assertThat(CallbackApplicationService.invalid("报文格式不正确").code())
            .isEqualTo(io.github.wxmc.domain.common.ErrorCodes.PARAM_INVALID);
    }

    @Test
    @DisplayName("unknown 渠道异常在验签失败时也写日志（不能因为渠道不可用就静默丢弃）")
    void unexpectedChannelErrorIsStillLogged() {
        fixture.channel.parseNotifyError = FakeChannel.fatalError();

        CallbackAck ack = ingest();

        assertThat(ack.accepted()).isFalse();
        assertThat(fixture.notifyLogs.all()).hasSize(1);
    }
}
