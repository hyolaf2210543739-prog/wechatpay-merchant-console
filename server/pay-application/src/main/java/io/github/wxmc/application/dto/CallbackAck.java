package io.github.wxmc.application.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 回调应答。微信要求成功时返回 {@code {"code":"SUCCESS","message":"成功"}} 且 HTTP 200，
 * 任何非 200 或非该结构都会被重试（企划书 11.8 第 7 步）。
 */
public record CallbackAck(boolean accepted, String reason) {

    public static CallbackAck ok() {
        return new CallbackAck(true, "成功");
    }

    public static CallbackAck duplicate() {
        return new CallbackAck(true, "重复通知，已忽略");
    }

    public static CallbackAck fail(String reason) {
        return new CallbackAck(false, reason);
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
