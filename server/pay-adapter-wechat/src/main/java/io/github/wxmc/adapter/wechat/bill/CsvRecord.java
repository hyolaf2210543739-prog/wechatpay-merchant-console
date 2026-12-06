package io.github.wxmc.adapter.wechat.bill;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简 CSV 行解析器（够用且可控，不做"通用 CSV 库"）。
 *
 * <p>为什么自己写而不用现成库：微信账单只有两条特殊规则，但都很关键——</p>
 * <ol>
 *   <li><b>前导反引号</b>：长数字（订单号）会被写成 {@code `4200001234...}，
 *       这是微信为了防止 Excel 把订单号变成科学计数法/日期。不剥离就会得到
 *       {@code `4200...} 这种永远匹配不上本地单的"单号"，并让整批对账变成"全是短款"；</li>
 *   <li><b>带引号的字段可能含逗号</b>（商品名称）。按 {@code String.split(",")} 直接切会把一行切错列，
 *       后续所有金额都会错位到别的列上。</li>
 * </ol>
 *
 * <p>因此这里实现最小状态机：支持双引号包裹、{@code ""} 转义、字段前后修饰符剥离；
 * 不支持嵌套换行（微信账单不会出现）。</p>
 */
final class CsvRecord {

    private CsvRecord() {
    }

    /** 把一行切成字段（已剥离反引号等修饰）。 */
    static List<String> split(String line) {
        List<String> cells = new ArrayList<>();
        if (line == null || line.isEmpty()) {
            cells.add("");
            return cells;
        }
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        int index = 0;
        while (index < line.length()) {
            char ch = line.charAt(index);
            if (inQuotes) {
                if (ch == '"') {
                    if (index + 1 < line.length() && line.charAt(index + 1) == '"') {
                        current.append('"');
                        index += 2;
                        continue;
                    }
                    inQuotes = false;
                } else {
                    current.append(ch);
                }
            } else if (ch == '"') {
                inQuotes = true;
            } else if (ch == ',') {
                cells.add(stripCell(current.toString()));
                current.setLength(0);
            } else {
                current.append(ch);
            }
            index++;
        }
        cells.add(stripCell(current.toString()));
        return cells;
    }

    /**
     * 剥离单元格修饰：BOM、首尾空白、前导反引号/单引号/等号、制表符。
     *
     * <p>{@code =} 与 {@code \t} 同样是防 Excel 公式注入的修饰，一并清掉，
     * 保证同一个字段只有一种规范形态（否则幂等键与单号匹配会时好时坏）。</p>
     */
    static String stripCell(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.replace("\uFEFF", "").replace("\u00A0", " ").trim();
        while (!value.isEmpty()) {
            char first = value.charAt(0);
            if (first == '`' || first == '\'' || first == '=' || first == '\t') {
                value = value.substring(1).trim();
            } else {
                break;
            }
        }
        return value;
    }
}
