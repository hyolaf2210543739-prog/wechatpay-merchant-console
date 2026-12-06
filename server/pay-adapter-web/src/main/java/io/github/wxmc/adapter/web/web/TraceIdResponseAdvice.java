package io.github.wxmc.adapter.web.web;

import io.github.wxmc.adapter.web.api.ApiResponse;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * 统一在响应体里补 {@code trace_id}。
 *
 * <p>放在 advice 里而不是每个 Controller 手写，避免"某个接口忘了带 trace_id，
 * 用户报障时恰好就是那个接口"。</p>
 */
@ControllerAdvice
public class TraceIdResponseAdvice implements ResponseBodyAdvice<Object> {

    @Override
    public boolean supports(MethodParameter returnType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return ApiResponse.class.isAssignableFrom(returnType.getParameterType());
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (body instanceof ApiResponse<?> apiResponse && apiResponse.traceId() == null) {
            return new ApiResponse<>(apiResponse.code(), apiResponse.message(), apiResponse.data(),
                TraceIdFilter.currentTraceId());
        }
        return body;
    }
}
