package io.github.wxmc.adapter.wechat.bill;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;

/**
 * 账单解析失败（类型化）。
 *
 * <p>两种失败必须区分，因为处置完全不同（企划书 13.2 第 2 步）：</p>
 * <ul>
 *   <li>{@link ErrorCodes#BILL_FORMAT_INVALID}：文件格式看不懂（编码、列名、汇总行缺失、金额非法）。
 *       通常是微信换了账单格式或我们下错了文件；</li>
 *   <li>{@link ErrorCodes#BILL_SUMMARY_MISMATCH}：文件自身说"我有 1000 笔 10000 元"，
 *       但解析出 998 笔 9987 元 —— 典型的<b>文件被截断</b>。必须整批失败重下，
 *       绝不能拿这种账单去和本地库比，否则会把一堆正常订单误判成长款/短款。</li>
 * </ul>
 *
 * <p>异常携带 {@code lineNo}：财务复核时要能一键定位到原文件那一行。</p>
 */
public class BillParseException extends DomainException {

    private static final long serialVersionUID = 1L;

    private final int lineNo;

    public BillParseException(String code, String message) {
        this(code, message, 0, null);
    }

    public BillParseException(String code, String message, int lineNo) {
        this(code, message, lineNo, null);
    }

    public BillParseException(String code, String message, int lineNo, Throwable cause) {
        super(code, lineNo > 0 ? message + " (第 " + lineNo + " 行)" : message, cause);
        this.lineNo = lineNo;
    }

    /** 出错行号（1 基，0 表示与具体行无关）。 */
    public int lineNo() {
        return lineNo;
    }

    public boolean isSummaryMismatch() {
        return ErrorCodes.BILL_SUMMARY_MISMATCH.equals(code());
    }
}
