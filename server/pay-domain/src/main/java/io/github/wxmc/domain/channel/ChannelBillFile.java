package io.github.wxmc.domain.channel;

import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillSummary;
import io.github.wxmc.domain.reconcile.BillType;
import java.util.List;

/**
 * 下载并解析后的账单文件。
 *
 * <p>{@code content} 是原始字节（用于留存与 SHA256 复核），
 * {@code rows} 是解析后的规范化行，{@code summary} 来自文件末尾汇总行。</p>
 */
public record ChannelBillFile(
    BillType billType,
    String fileName,
    byte[] content,
    String contentType,
    BillSummary summary,
    List<BillRow> rows
) {

    public ChannelBillFile {
        content = content.clone();
        // 防御性拷贝：账单行集合一旦被外部持有，调用方可能在别处悄悄改它，
        // 导致"同一份账单两次比对结果不同"这种几乎无法复现的事故。
        rows = List.copyOf(rows);
    }

    /** 始终返回副本：原始字节是"事后复核"的证据，绝不允许被外部改写。 */
    @Override
    public byte[] content() {
        return content.clone();
    }

    /**
     * 原文件 SHA-256（对"原始字节"计算，而不是对解码后的字符串）。
     *
     * <p>对字符串计算会因编码/换行规范化而得出与文件不同的哈希，
     * 事后复核就无法证明"我们存的正是当时下载的那一份"（企划书 13.2 第 3 步）。</p>
     */
    public String sha256() {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(content);
            StringBuilder sb = new StringBuilder(hashed.length * 2);
            for (byte b : hashed) {
                sb.append(String.format("%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new io.github.wxmc.domain.common.DomainException(io.github.wxmc.domain.common.ErrorCodes.INTERNAL_ERROR,
                "当前 JRE 不支持 SHA-256");
        }
    }
}
