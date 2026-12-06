package io.github.wxmc.application.port;

/**
 * 账单原文件存储端口（对象存储 / 本地磁盘）。
 *
 * <p>原文件必须留痕（企划书 13.2 第 3 步）：事后复核、监管抽查、差异复盘都靠它。</p>
 */
public interface BillStorage {

    /**
     * 保存原文件并返回存储路径。
     */
    String store(String fileName, byte[] content, String contentType);

    byte[] load(String storagePath);
}
