package io.github.wxmc.adapter.wechat.bill;

import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillSummary;
import io.github.wxmc.domain.reconcile.BillType;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * 微信账单 CSV 解析（交易 / 退款 / 资金三类共用）。
 *
 * <p>账单解析是资金链路上"最脏"的一环，这里逐条落实企划书 13.2 的要求：</p>
 * <ul>
 *   <li><b>编码探测</b>：UTF-8 BOM → UTF-8 → GBK，全部使用<b>严格解码</b>
 *       （{@code CodingErrorAction.REPORT}）。宽松解码会把乱码替换成 {@code ?}，
 *       结果"解析成功、单号全错"，比直接失败危险得多；</li>
 *   <li><b>前导反引号剥离</b>：见 {@link CsvRecord}；</li>
 *   <li><b>表头中英文兼容</b>：见 {@link BillColumns}，未知列忽略；</li>
 *   <li><b>金额精确转分</b>：见 {@link BillAmounts}，全程整数，禁浮点；</li>
 *   <li><b>汇总行 → {@link BillSummary}</b> 并由 {@link ParsedBill#verifySummary()} 做完整性校验；</li>
 *   <li><b>行号保留</b>：{@code BillRow.lineNo} 是原始文件行号（1 基），
 *       财务复核要能一键回到原文件那一行。</li>
 * </ul>
 *
 * <p>无状态、线程安全。</p>
 */
public final class BillCsvParser {

    private static final Charset GBK = Charset.forName("GBK");
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    /**
     * 解析账单。
     *
     * @param content  账单原始字节（允许 gzip 压缩，会自动解压）
     * @param billType 账单类型（写入每行的 {@code BillRow.billType}）
     * @throws BillParseException 编码无法识别、表头缺关键列、金额非法、缺少汇总行
     */
    public ParsedBill parse(byte[] content, BillType billType) {
        if (content == null || content.length == 0) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "账单内容为空");
        }
        byte[] raw = gunzipIfNeeded(content);
        DecodedText decoded = decode(raw);
        List<String> lines = splitLines(decoded.text());
        int headerIndex = firstNonBlankLine(lines);
        if (headerIndex < 0) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "账单没有任何内容");
        }
        List<String> header = CsvRecord.split(lines.get(headerIndex));
        BillColumns.ColumnMap columns = BillColumns.ColumnMap.of(header);
        columns.requireIdentifiable(billType.name());

        List<BillRow> rows = new ArrayList<>();
        Money aggregated = Money.ZERO;
        BillSummary summary = null;
        int index = headerIndex + 1;
        while (index < lines.size()) {
            String line = lines.get(index);
            if (line.isBlank()) {
                index++;
                continue;
            }
            List<String> cells = CsvRecord.split(line);
            if (BillColumns.isSummaryHeader(cells)) {
                summary = readSummary(lines, index, cells);
                break;
            }
            rows.add(buildRow(billType, index + 1, columns, cells));
            aggregated = aggregated.plus(columns.summaryBaseAmount(cells));
            index++;
        }
        if (summary == null) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "账单缺少汇总行（文件可能被截断）");
        }
        return new ParsedBill(billType, decoded.charset(), rows, summary, aggregated);
    }

    private BillSummary readSummary(List<String> lines, int headerIndex, List<String> headerCells) {
        for (int index = headerIndex + 1; index < lines.size(); index++) {
            if (lines.get(index).isBlank()) {
                continue;
            }
            return BillColumns.parseSummary(headerCells, CsvRecord.split(lines.get(index)));
        }
        throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "汇总行表头存在但缺少汇总数值", headerIndex + 1);
    }

    private static BillRow buildRow(BillType billType, int lineNo, BillColumns.ColumnMap columns, List<String> cells) {
        String outTradeNo = columns.text(cells, columns.outTradeNo());
        String outRefundNo = columns.text(cells, columns.outRefundNo());
        String transactionId = columns.text(cells, columns.transactionId());
        if (outTradeNo == null && outRefundNo == null && transactionId == null) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID,
                "数据行找不到任何单号（对账无法定位到本地单）", lineNo);
        }
        return new BillRow(lineNo, billType, outTradeNo, outRefundNo, transactionId,
            columns.money(cells, columns.amount()),
            columns.money(cells, columns.refundAmount()),
            columns.money(cells, columns.feeAmount()),
            columns.text(cells, columns.tradeState()),
            columns.text(cells, columns.tradeTime()));
    }

    private static byte[] gunzipIfNeeded(byte[] content) {
        boolean gzip = content.length > 2 && (content[0] & 0xFF) == 0x1F && (content[1] & 0xFF) == 0x8B;
        if (!gzip) {
            return content;
        }
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(content))) {
            return in.readAllBytes();
        } catch (IOException ex) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "账单 gzip 解压失败", 0, ex);
        }
    }

    /**
     * 编码探测：BOM 优先，其次严格 UTF-8，最后严格 GBK。
     *
     * <p>顺序不能反：GBK 几乎能"解码成功"任意字节序列，先试 GBK 会让 UTF-8 账单变成乱码；
     * 而 UTF-8 的严格解码对 GBK 字节几乎必然失败，所以这个顺序是安全的。</p>
     */
    static DecodedText decode(byte[] content) {
        if (startsWith(content, UTF8_BOM)) {
            byte[] body = new byte[content.length - UTF8_BOM.length];
            System.arraycopy(content, UTF8_BOM.length, body, 0, body.length);
            String text = decodeStrict(body, StandardCharsets.UTF_8);
            if (text == null) {
                throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "声明为 UTF-8 BOM 但内容不是合法 UTF-8");
            }
            return new DecodedText(StandardCharsets.UTF_8, text);
        }
        String utf8 = decodeStrict(content, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return new DecodedText(StandardCharsets.UTF_8, utf8);
        }
        String gbk = decodeStrict(content, GBK);
        if (gbk != null) {
            return new DecodedText(GBK, gbk);
        }
        throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "账单编码无法识别（既不是 UTF-8 也不是 GBK）");
    }

    private static String decodeStrict(byte[] content, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer buffer = decoder.decode(ByteBuffer.wrap(content));
            return buffer.toString();
        } catch (CharacterCodingException ex) {
            return null;
        }
    }

    private static boolean startsWith(byte[] content, byte[] prefix) {
        if (content.length < prefix.length) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if (content[index] != prefix[index]) {
                return false;
            }
        }
        return true;
    }

    /** 按 \r\n / \n / \r 切行并保留空行占位，保证行号与原始文件一致。 */
    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        int index = 0;
        while (index < text.length()) {
            char ch = text.charAt(index);
            if (ch == '\n' || ch == '\r') {
                lines.add(text.substring(start, index));
                if (ch == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n') {
                    index++;
                }
                start = index + 1;
            }
            index++;
        }
        if (start < text.length()) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    private static int firstNonBlankLine(List<String> lines) {
        for (int index = 0; index < lines.size(); index++) {
            if (!lines.get(index).isBlank()) {
                return index;
            }
        }
        return -1;
    }

    /** 解码结果（编码一并留痕，排查乱码时第一现场）。 */
    record DecodedText(Charset charset, String text) {
    }
}
