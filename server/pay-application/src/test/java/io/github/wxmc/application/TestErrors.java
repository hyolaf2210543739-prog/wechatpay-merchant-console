package io.github.wxmc.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.wxmc.domain.common.DomainException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

/**
 * 断言"被拒绝"的方式统一收在这里。
 *
 * <p>资金系统里"没抛异常"不等于"对了"，但"抛了异常"必须抛对<b>错误码</b>：
 * 前端与运维都依赖错误码判断要不要重试，抛错码等于让用户重试一笔已成功的操作。</p>
 */
public final class TestErrors {

    private TestErrors() {
    }

    public static DomainException thrown(ThrowingCallable callable) {
        Throwable thrown = catchThrowable(callable);
        assertThat(thrown).as("期望抛出 DomainException，实际 %s", thrown).isInstanceOf(DomainException.class);
        return (DomainException) thrown;
    }

    public static void assertCode(String expectedCode, ThrowingCallable callable) {
        DomainException exception = thrown(callable);
        assertThat(exception.code()).as("错误码（%s）", exception.getMessage()).isEqualTo(expectedCode);
    }
}
