package io.github.wxmc.adapter.web.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.wxmc.domain.common.ErrorCodes;

/**
 * 统一响应体（企划书 8）：{@code {code, message, data, trace_id}}。
 *
 * <p>{@code message} 永不含堆栈、SQL、内部路径（附录 A）；
 * {@code trace_id} 让用户报障时能把"一次点击"和后台日志对上。</p>
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApiResponse<T>(
    String code,
    String message,
    T data,
    @JsonProperty("trace_id") String traceId
) {

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>("0", "ok", data, null);
    }

    public static <T> ApiResponse<T> ok(T data, String traceId) {
        return new ApiResponse<>("0", "ok", data, traceId);
    }

    public static <T> ApiResponse<T> fail(String code, String message, String traceId) {
        return new ApiResponse<>(code, message, null, traceId);
    }

    public static ApiResponse<Void> internalError(String traceId) {
        return fail(ErrorCodes.INTERNAL_ERROR, "服务暂时不可用，请稍后重试", traceId);
    }
}
