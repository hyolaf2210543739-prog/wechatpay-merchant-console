package io.github.wxmc.domain.audit;

/** 审计结果。失败同样要留痕（谁尝试做了什么、被拒原因）。 */
public enum AuditResult {
    SUCCESS,
    FAIL,
    DENIED
}
