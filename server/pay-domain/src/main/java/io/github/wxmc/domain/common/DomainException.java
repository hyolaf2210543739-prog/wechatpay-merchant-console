package io.github.wxmc.domain.common;

import java.util.Objects;

/**
 * 领域异常：任何违反业务不变式的操作都在这里终结。
 *
 * <p>携带稳定的 5 位错误码，便于前端映射文案与运维按码聚合告警；
 * 消息只描述业务事实，不含实现细节。</p>
 */
public class DomainException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String code;

    public DomainException(String code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public DomainException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public String code() {
        return code;
    }

    /** 便于日志与告警按码聚合：{@code [30003] 订单状态不允许该操作}。 */
    @Override
    public String toString() {
        return "DomainException[" + code + "] " + getMessage();
    }
}
