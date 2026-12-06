package io.github.wxmc.application.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 回调应答。微信要求成功时返回 {@code {"code":"SUCCESS","message":"成功"}} 且 HTTP 200，
 * 任何非 200 或非该结构都会被重试（企划书 11.8 第 7 步）。
 */
public record CallbackAck(boolean accepted, String reason, int httpStatus) {

    /**
     * 兼容构造器：默认 200。
     */
    public CallbackAck(boolean accepted, String reason) {
        this(accepted, reason, accepted ? 200 : 401);
    }

    public static CallbackAck ok() {
        return new CallbackAck(true, "成功", 200);
    }

    public static CallbackAck duplicate() {
        return new CallbackAck(true, "重复通知，已忽略", 200);
    }

    public static CallbackAck fail(String reason) {
        return new CallbackAck(false, reason, 401);
    }

    /**
     * 我方暂时不可用（如平台证书刷新失败）：应回 503 让微信退避重试，
     * 而不是 401——否则排障时会被误判成"签名不对"。
     */
    public static CallbackAck temporaryUnavailable(String reason) {
        return new CallbackAck(false, reason, 503);
    }

    @JsonProperty("code")
    public String code() {
        return accepted ? "SUCCESS" : "FAIL";
    }

    @JsonProperty("message")
    public String message() {
        return reason;
    }
}
