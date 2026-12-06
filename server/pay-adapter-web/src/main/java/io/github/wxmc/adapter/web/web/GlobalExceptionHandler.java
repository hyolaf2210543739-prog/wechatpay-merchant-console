package io.github.wxmc.adapter.web.web;

import io.github.wxmc.adapter.web.api.ApiResponse;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局异常映射：把领域错误码翻译成 HTTP 状态 + 稳定文案。
 *
 * <p>三条纪律：</p>
 * <ol>
 *   <li>永不把异常堆栈、SQL、类名返回给调用方（附录 A "错误响应不泄露堆栈与内部路径"）；</li>
 *   <li>参数类错误一律 400，认证 401，越权 403，资源不存在 404，状态冲突 409，限流 429；</li>
 *   <li>未知异常统一 500 + {@code trace_id}，完整堆栈只进日志。</li>
 * </ol>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<ApiResponse<Void>> handleDomain(DomainException ex, HttpServletRequest request) {
        String traceId = TraceIdFilter.currentTraceId();
        HttpStatus status = mapStatus(ex.code());
        if (status.is5xxServerError()) {
            log.error("领域异常 code={} path={} trace={}", ex.code(), request.getRequestURI(), traceId, ex);
        } else {
            log.info("业务拒绝 code={} msg={} path={} trace={}", ex.code(), ex.getMessage(),
                request.getRequestURI(), traceId);
        }
        return ResponseEntity.status(status).body(ApiResponse.fail(ex.code(), ex.getMessage(), traceId));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class,
        HttpMessageNotReadableException.class, MissingRequestHeaderException.class,
        IllegalArgumentException.class})
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception ex) {
        String traceId = TraceIdFilter.currentTraceId();
        String message = "请求参数不合法";
        if (ex instanceof MethodArgumentNotValidException valid && valid.getBindingResult().hasFieldErrors()) {
            message = valid.getBindingResult().getFieldErrors().get(0).getDefaultMessage();
        }
        return ResponseEntity.badRequest().body(ApiResponse.fail(ErrorCodes.PARAM_INVALID, message, traceId));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(AccessDeniedException ex) {
        String traceId = TraceIdFilter.currentTraceId();
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(ApiResponse.fail(ErrorCodes.FORBIDDEN, "没有该操作的权限", traceId));
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiResponse<Void>> handleAuthentication(AuthenticationException ex) {
        String traceId = TraceIdFilter.currentTraceId();
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
            .body(ApiResponse.fail(ErrorCodes.UNAUTHENTICATED, "登录状态无效，请重新登录", traceId));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(NoResourceFoundException ex) {
        String traceId = TraceIdFilter.currentTraceId();
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(ApiResponse.fail(ErrorCodes.NOT_FOUND, "资源不存在", traceId));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnknown(Exception ex, HttpServletRequest request) {
        String traceId = TraceIdFilter.currentTraceId();
        log.error("未处理异常 path={} trace={}", request.getRequestURI(), traceId, ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(ApiResponse.internalError(traceId));
    }

    /**
     * 错误码 → HTTP 状态。分段规则见 {@link ErrorCodes}。
     */
    static HttpStatus mapStatus(String code) {
        if (code == null) {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
        if (code.equals(ErrorCodes.UNAUTHENTICATED) || code.equals(ErrorCodes.MFA_REQUIRED)
            || code.equals(ErrorCodes.TOKEN_REUSED)) {
            return HttpStatus.UNAUTHORIZED;
        }
        if (code.equals(ErrorCodes.FORBIDDEN) || code.equals(ErrorCodes.PERMISSION_DENIED)
            || code.equals(ErrorCodes.DATA_SCOPE_DENIED)) {
            return HttpStatus.FORBIDDEN;
        }
        if (code.equals(ErrorCodes.RATE_LIMITED) || code.equals(ErrorCodes.LOGIN_LOCKED)
            || code.equals(ErrorCodes.MFA_INVALID)) {
            return HttpStatus.TOO_MANY_REQUESTS;
        }
        if (code.equals(ErrorCodes.IDEMPOTENCY_CONFLICT) || code.equals(ErrorCodes.ORDER_ALREADY_PAID)
            || code.equals(ErrorCodes.ORDER_DUPLICATED) || code.equals(ErrorCodes.REFUND_DUPLICATED)
            || code.equals(ErrorCodes.RECONCILE_ALREADY_CLOSED)) {
            return HttpStatus.CONFLICT;
        }
        if (code.endsWith("01") && code.startsWith("3")) {
            // 30001 ORDER_NOT_FOUND 这一类"查不到"
            return HttpStatus.NOT_FOUND;
        }
        return switch (code.substring(0, 1)) {
            case "1" -> code.equals(ErrorCodes.NOT_FOUND) ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            case "2", "3", "4", "5", "6", "7" -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
