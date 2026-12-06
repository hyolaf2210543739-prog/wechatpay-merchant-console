package io.github.wxmc.application.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.domain.common.ErrorCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 回调任务编解码。
 *
 * <p>落库格式必须能"三个月后重放"：那时渠道早已查不到原始报文，
 * 所以契约是「标准化任务 + 解密明文快照」一起存。</p>
 */
class NotifyTaskCodecTest {

    private final NotifyTaskCodec codec = new NotifyTaskCodec(new ObjectMapper());

    private static NotifyTask task() {
        return new NotifyTask(88L, 12L, "TRANSACTION.SUCCESS", "res-1", "WXMC0000000099", "4200001", null,
            "SUCCESS", 10_000L, 10_000L, 0L, "oOpenId", "2026-12-06T03:00:00Z", null);
    }

    @Test
    @DisplayName("编解码往返：任务字段一个都不能丢（丢了就等于丢了重放能力）")
    void roundTripKeepsEveryField() {
        NotifyTask original = task();

        String stored = codec.encode(original, "{\"out_trade_no\":\"WXMC0000000099\"}");
        NotifyTask decoded = codec.decode(stored);

        assertThat(decoded).isEqualTo(original);
        assertThat(stored).contains("\"raw\"").contains("WXMC0000000099");
    }

    @Test
    @DisplayName("退款事件的退款状态也要原样回放（猜错会把在途退款永远挂住）")
    void refundStateRoundTrip() {
        NotifyTask refund = new NotifyTask(88L, 12L, "REFUND.SUCCESS", "res-r", "WXMC0000000099", null,
            "WXRFTEST0001", "SUCCESS", 0L, 0L, 2_000L, null, "2026-12-06T03:00:00Z", "CLOSED");

        NotifyTask decoded = codec.decode(codec.encode(refund, "{}"));

        assertThat(decoded.refundState()).isEqualTo("CLOSED");
        assertThat(decoded.outRefundNo()).isEqualTo("WXRFTEST0001");
    }

    @Test
    @DisplayName("缺少任务载荷：抛 10007（数据损坏要立刻暴露，不能当成空任务继续跑）")
    void missingTaskPayloadIsRejected() {
        TestErrors.assertCode(ErrorCodes.INTERNAL_ERROR, () -> codec.decode("{\"raw\":\"{}\"}"));
    }

    @Test
    @DisplayName("非法 JSON：抛 50002（账单格式类错误码，便于把“报文坏了”和“系统坏了”分开）")
    void brokenJsonIsRejected() {
        TestErrors.assertCode(ErrorCodes.BILL_FORMAT_INVALID, () -> codec.decode("not-a-json"));
        TestErrors.assertCode(ErrorCodes.BILL_FORMAT_INVALID, () -> codec.decode("{\"task\":\"not-an-object\"}"));
    }
}
