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
    }
}
