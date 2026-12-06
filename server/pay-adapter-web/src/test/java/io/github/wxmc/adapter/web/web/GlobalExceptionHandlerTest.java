package io.github.wxmc.adapter.web.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.domain.common.ErrorCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class GlobalExceptionHandlerTest {

    @Test
    @DisplayName("错误码 → HTTP 状态映射：认证 401、越权 403、冲突 409、限流 429、不存在 404")
    void statusMapping() {
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.UNAUTHENTICATED)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.TOKEN_REUSED)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.MFA_REQUIRED)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.FORBIDDEN)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.DATA_SCOPE_DENIED)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.ORDER_ALREADY_PAID)).isEqualTo(HttpStatus.CONFLICT);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.IDEMPOTENCY_CONFLICT))
            .isEqualTo(HttpStatus.CONFLICT);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.RATE_LIMITED))
            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.LOGIN_LOCKED))
            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.ORDER_NOT_FOUND)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.PARAM_INVALID)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.REFUND_AMOUNT_EXCEEDED))
            .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(GlobalExceptionHandler.mapStatus(ErrorCodes.INTERNAL_ERROR))
            .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(GlobalExceptionHandler.mapStatus(null)).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }
}
