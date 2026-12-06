package io.github.wxmc.adapter.wechat.notify;

import io.github.wxmc.domain.common.DomainException;

/**
 * 回调验签/解密失败的类型化异常（企划书 11.8）。
 *
 * <p><b>绝不吞异常</b>：回调是"不验签就敢入账"的最危险入口，任何一步失败都必须中止处理
 * 并记录下来。这个异常同时带上"建议的 HTTP 状态码"，让回调网关可以一句话返回正确语义：</p>
 * <ul>
 *   <li>413 报文超限：直接拒收，不读业务；</li>
 *   <li>401 验签/时间戳/解密失败：可能是伪造也可能是我们证书旧了，微信会重试；</li>
 *   <li>400 报文结构非法：微信不会因为我们返回 400 而无限重试，但也确实是脏数据；</li>
 *   <li>503 平台证书暂不可用：告诉微信"我们这边临时不可用，请重试"，
 *       比返回 200 丢掉这笔回调安全得多。</li>
 * </ul>
 */
public class NotifyVerificationException extends DomainException {

    private static final long serialVersionUID = 1L;

    private final Reason reason;
    private final String detail;

    public NotifyVerificationException(Reason reason, String detail) {
        super(reason.errorCode(), reason.label() + ": " + detail);
        this.reason = reason;
        this.detail = detail;
    }

    public NotifyVerificationException(Reason reason, String detail, Throwable cause) {
        super(reason.errorCode(), reason.label() + ": " + detail, cause);
        this.reason = reason;
        this.detail = detail;
    }

    public Reason reason() {
        return reason;
    }

    public String detail() {
        return detail;
    }

    /** 回调网关应当返回的 HTTP 状态码。 */
    public int httpStatus() {
        return reason.httpStatus();
    }

    @Override
    public String toString() {
        return "NotifyVerificationException[" + reason.name() + "] " + getMessage();
    }

    /** 失败原因（每一项都对应企划书 11.8 的一个步骤）。 */
    public enum Reason {

        /** 步骤 1：报文 > 64KB。 */
        BODY_TOO_LARGE(413, "10001", "回通报文超过 64KB 上限"),
        /** 缺少微信签名头。 */
        MISSING_HEADER(400, "10001", "回调缺少必要签名头"),
        /** 签名头格式非法（时间戳不是数字等）。 */
        MALFORMED_HEADER(400, "10001", "回调签名头格式非法"),
        /** 签名方案不是 WECHATPAY2-SHA256-RSA2048。 */
        UNSUPPORTED_SIGNATURE_TYPE(400, "10001", "不支持的回调签名方案"),
        /** 步骤 3：时间戳偏差 > 5 分钟。 */
        TIMESTAMP_OUT_OF_WINDOW(401, "10002", "回调时间戳超出 ±5 分钟窗口"),
        /** 步骤 2：验签失败。 */
        SIGNATURE_INVALID(401, "10002", "回调验签失败"),
        /** 平台证书暂不可用（拉取失败/未命中）：可让微信重试。 */
        PLATFORM_CERT_UNAVAILABLE(503, "30006", "平台证书暂不可用"),
        /** 报文不是合法 JSON 或缺少必要字段。 */
        MALFORMED_PAYLOAD(400, "10001", "回调报文结构非法"),
        /** resource.ciphertext 的算法不是 AEAD_AES_256_GCM。 */
        UNSUPPORTED_ALGORITHM(400, "10001", "不支持的回调加密算法"),
        /** 步骤 4：AEAD 解密失败（含 AEAD tag 校验失败）。 */
        DECRYPT_FAILED(401, "10002", "回调解密失败"),
        /** 回调被路由到了错误的商户。 */
        MERCHANT_MISMATCH(400, "10001", "回调商户与当前商户不一致");

        private final int httpStatus;
        private final String errorCode;
        private final String label;

        Reason(int httpStatus, String errorCode, String label) {
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
            this.label = label;
        }

        public int httpStatus() {
            return httpStatus;
        }

        public String errorCode() {
            return errorCode;
        }

        public String label() {
            return label;
        }
    }
}
