package io.github.wxmc.adapter.web.web;

import io.github.wxmc.adapter.web.api.ApiResponse;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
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

    private static final Logger LOG = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<ApiResponse<Void>> handleDomain(DomainException ex, HttpServletRequest request) {
        String traceId = TraceIdFilter.currentTraceId();
        HttpStatus status = mapStatus(ex.code());
        if (status.is5xxServerError()) {
            LOG.error("领域异常 code={} path={} trace={}", ex.code(), request.getRequestURI(), traceId, ex);
        } else {
            LOG.info("业务拒绝 code={} msg={} path={} trace={}", ex.code(), ex.getMessage(),
                request.getRequestURI(), traceId);
        }
        return ResponseEntity.status(status).body(ApiResponse.fail(ex.code(), ex.getMessage(), traceId));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class,
        HttpMessageNotReadableException.class, MissingRequestHeaderException.class,
        MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class,
        ConstraintViolationException.class, IllegalArgumentException.class})
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception ex) {
        String traceId = TraceIdFilter.currentTraceId();
        String message = "请求参数不合法";
        if (ex instanceof MethodArgumentNotValidException valid && valid.getBindingResult().hasFieldErrors()) {
            message = valid.getBindingResult().getFieldErrors().get(0).getDefaultMessage();
        }
        return ResponseEntity.badRequest().body(ApiResponse.fail(ErrorCodes.PARAM_INVALID, message, traceId));
    }

    /**
     * 数据库唯一键冲突：业务上等价于"资源已存在/并发写入"。
     *
     * <p>统一映射 409 并给出稳定文案，绝不能把 SQL 与索引名透给调用方（附录 A）。</p>
     */
    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<ApiResponse<Void>> handleDuplicateKey(DuplicateKeyException ex) {
        String traceId = TraceIdFilter.currentTraceId();
        LOG.info("唯一键冲突 trace={}", traceId);
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiResponse.fail(ErrorCodes.IDEMPOTENCY_CONFLICT, "资源已存在或正在被并发创建", traceId));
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
        LOG.error("未处理异常 path={} trace={}", request.getRequestURI(), traceId, ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(ApiResponse.internalError(traceId));
    }

    /**
     * 需要特殊 HTTP 语义的错误码（其余按分段兜底）。
     *
     * <p>用查表而不是一长串 if：错误码会持续增加，
     * 每加一条都改逻辑分支既易错也难看懂（本方法曾因此触发圈复杂度门禁）。</p>
     */
    private static final java.util.Map<String, HttpStatus> SPECIAL_STATUS = java.util.Map.ofEntries(
        java.util.Map.entry(ErrorCodes.INTERNAL_ERROR, HttpStatus.INTERNAL_SERVER_ERROR),
        java.util.Map.entry(ErrorCodes.UNAUTHENTICATED, HttpStatus.UNAUTHORIZED),
        java.util.Map.entry(ErrorCodes.MFA_REQUIRED, HttpStatus.UNAUTHORIZED),
        java.util.Map.entry(ErrorCodes.TOKEN_REUSED, HttpStatus.UNAUTHORIZED),
        java.util.Map.entry(ErrorCodes.FORBIDDEN, HttpStatus.FORBIDDEN),
        java.util.Map.entry(ErrorCodes.PERMISSION_DENIED, HttpStatus.FORBIDDEN),
        java.util.Map.entry(ErrorCodes.DATA_SCOPE_DENIED, HttpStatus.FORBIDDEN),
        java.util.Map.entry(ErrorCodes.RATE_LIMITED, HttpStatus.TOO_MANY_REQUESTS),
        java.util.Map.entry(ErrorCodes.LOGIN_LOCKED, HttpStatus.TOO_MANY_REQUESTS),
        // 动态码错误是认证失败，不是限流；前端据此区分"重试"与"重新登录"
        java.util.Map.entry(ErrorCodes.MFA_INVALID, HttpStatus.UNAUTHORIZED),
        java.util.Map.entry(ErrorCodes.IDEMPOTENCY_CONFLICT, HttpStatus.CONFLICT),
        java.util.Map.entry(ErrorCodes.ORDER_ALREADY_PAID, HttpStatus.CONFLICT),
        java.util.Map.entry(ErrorCodes.ORDER_DUPLICATED, HttpStatus.CONFLICT),
        java.util.Map.entry(ErrorCodes.REFUND_DUPLICATED, HttpStatus.CONFLICT),
        java.util.Map.entry(ErrorCodes.RECONCILE_ALREADY_CLOSED, HttpStatus.CONFLICT),
        java.util.Map.entry(ErrorCodes.NOT_FOUND, HttpStatus.NOT_FOUND),
        java.util.Map.entry(ErrorCodes.MERCHANT_NOT_FOUND, HttpStatus.NOT_FOUND),
        java.util.Map.entry(ErrorCodes.ORDER_NOT_FOUND, HttpStatus.NOT_FOUND),
        java.util.Map.entry(ErrorCodes.REFUND_NOT_FOUND, HttpStatus.NOT_FOUND),
        java.util.Map.entry(ErrorCodes.RECONCILE_BATCH_NOT_FOUND, HttpStatus.NOT_FOUND),
        java.util.Map.entry(ErrorCodes.RECONCILE_DIFF_NOT_FOUND, HttpStatus.NOT_FOUND));

    /**
     * 错误码 → HTTP 状态（分段规则见 {@link ErrorCodes}）。
     */
    static HttpStatus mapStatus(String code) {
        if (code == null || code.length() < 5) {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
        HttpStatus special = SPECIAL_STATUS.get(code);
        if (special != null) {
            return special;
        }
        return switch (code.charAt(0)) {
            case '1', '2', '3', '4', '5', '6', '7' -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
