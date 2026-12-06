package io.github.wxmc.adapter.wechat.bill;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.api.WechatApiCaller;
import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.adapter.wechat.http.WechatHttpRequest;
import io.github.wxmc.adapter.wechat.http.WechatHttpResponse;
import io.github.wxmc.adapter.wechat.http.WechatHttpTransportException;
import io.github.wxmc.domain.channel.BillQuery;
import io.github.wxmc.domain.channel.ChannelBillFile;
import io.github.wxmc.domain.channel.ChannelContext;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.reconcile.BillType;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * T+1 账单下载（{@link BillType} 三类：交易 / 退款 / 资金）。
 *
 * <p>流程与企划书 13.2 前 3 步一致：申请账单 → 拿到 {@code download_url} → 下载原文件 →
 * 校验摘要 → 解析 → 完整性校验。几个"不做就会出事"的点：</p>
 * <ul>
 *   <li><b>下载也必须用同一个受信任的 HTTP 客户端</b>：{@code download_url} 是预签名地址
 *       （不需要 Authorization 头），但<b>必须</b>走同一个启用 TLS 校验的客户端，
 *       绝不能为了下载方便另建一个 {@code trustAll} 客户端（企划书 11.4）；</li>
 *   <li><b>校验 {@code hash_value}</b>：账单是资金凭证，下载截断/被代理改写必须能发现。
 *       摘要不匹配按"可重试"处理（重新申请账单通常能拿到完整文件）；</li>
 *   <li><b>原文件原样返回</b>：{@code ChannelBillFile.content} 是下载到的原始字节，
 *       上层要按它算 SHA256 存 {@code reconcile_batch}（企划书 13.2 第 3 步）。</li>
 * </ul>
 */
public final class BillDownloader {

    private static final Logger LOG = LoggerFactory.getLogger(BillDownloader.class);

    private static final String CHANNEL_CODE_DOWNLOAD_FAILED = "BILL_DOWNLOAD_FAILED";
    private static final String CHANNEL_CODE_HASH_MISMATCH = "BILL_HASH_MISMATCH";
    private static final String CHANNEL_CODE_BAD_META = "BILL_META_INVALID";
    private static final String CSV_CONTENT_TYPE = "text/csv";

    private final WechatApiCaller caller;
    private final WechatHttpClient httpClient;
    private final BillCsvParser parser;
    private final WechatPaySettings settings;

    public BillDownloader(WechatApiCaller caller, WechatHttpClient httpClient, BillCsvParser parser,
                          WechatPaySettings settings) {
        this.caller = Objects.requireNonNull(caller, "caller");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.parser = Objects.requireNonNull(parser, "parser");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * 下载并解析账单。
     *
     * @throws ChannelException    下载/摘要/元数据失败（带 retryable）
     * @throws BillParseException  文件格式非法或汇总不一致（整批应失败重下）
     */
    public ChannelBillFile download(BillQuery query) {
        Objects.requireNonNull(query, "query");
        ChannelContext context = Objects.requireNonNull(query.context(), "context");
        BillType billType = Objects.requireNonNull(query.billType(), "billType");
        LocalDate billDate = Objects.requireNonNull(query.billDate(), "billDate");

        JsonNode meta = caller.get(buildMetaPath(billType, billDate, context));
        String downloadUrl = meta.path("download_url").asText("");
        if (downloadUrl.isBlank()) {
            throw new ChannelException("账单元数据缺少 download_url: " + billType.label(),
                CHANNEL_CODE_BAD_META, true);
        }
        byte[] content = fetchFile(downloadUrl, billType);
        verifyHash(content, meta.path("hash_type").asText(""), meta.path("hash_value").asText(""), billType);
        ParsedBill parsed = parser.parse(content, billType);
        parsed.verifySummary();
        String fileName = fileNameOf(downloadUrl, billType, billDate);
        LOG.info("账单下载完成 type={} date={} rows={} amount={} file={}", billType.name(), billDate,
            parsed.rowCount(), parsed.aggregatedAmount().toYuanString(), fileName);
        return new ChannelBillFile(billType, fileName, content, CSV_CONTENT_TYPE, parsed.summary(), parsed.rows());
    }

    /**
     * 构造"申请账单"的路径。
     *
     * <p>服务商模式要额外带 {@code sub_mchid}（账单按特约商户出）；资金账单在服务商模式下
     * 是另一个路径 {@code /v3/bill/sub-merchant-fundflowbill}。这三处差异写错的表现都是
     * "下载到空账单"或 404，而对账任务会把它当成"当天没有交易"。</p>
     */
    private String buildMetaPath(BillType billType, LocalDate billDate, ChannelContext context) {
        StringBuilder path = new StringBuilder();
        boolean partner = context.partnerMode() && context.hasCompletePartnerParams();
        switch (billType) {
            case TRADE -> path.append("/v3/bill/tradebill?bill_date=").append(billDate)
                .append("&bill_type=ALL");
            case REFUND -> path.append("/v3/bill/refundbill?bill_date=").append(billDate);
            case FUND -> path.append(partner ? "/v3/bill/sub-merchant-fundflowbill" : "/v3/bill/fundflowbill")
                .append("?bill_date=").append(billDate)
                .append("&account_type=Basic");
            default -> throw new ChannelException("不支持的账单类型: " + billType, CHANNEL_CODE_BAD_META, false);
        }
        if (partner) {
            path.append("&sub_mchid=").append(context.merchantNo());
        }
        return path.toString();
    }

    private byte[] fetchFile(String downloadUrl, BillType billType) {
        WechatHttpResponse response;
        try {
            response = httpClient.execute(WechatHttpRequest.get(downloadUrl, Map.of(
                "Accept", "*/*",
                "User-Agent", settings.userAgent())));
        } catch (WechatHttpTransportException ex) {
            throw new ChannelException("账单文件下载失败: " + billType.label(), ex.channelCode(),
                ex.retryable(), ex);
        }
        if (!response.isSuccessful()) {
            throw new ChannelException("账单文件下载失败 status=" + response.statusCode() + " type=" + billType.label(),
                CHANNEL_CODE_DOWNLOAD_FAILED, response.statusCode() >= 500 || response.statusCode() == 429);
        }
        if (response.body().length == 0) {
            throw new ChannelException("账单文件为空: " + billType.label(), CHANNEL_CODE_DOWNLOAD_FAILED, true);
        }
        return response.body();
    }

    /**
     * 校验微信返回的文件摘要（{@code hash_type} + {@code hash_value}）。
     *
     * <p>摘要缺失时只记 warn、不失败：微信早期账单接口不返回摘要，
     * 这时完整性由"汇总行 vs 解析结果"兜底；一旦有摘要就必须严格校验。</p>
     */
    private void verifyHash(byte[] content, String hashType, String hashValue, BillType billType) {
        if (hashType.isBlank() || hashValue.isBlank()) {
            LOG.warn("账单未返回摘要，跳过文件摘要校验 type={}", billType.name());
            return;
        }
        String algorithm = switch (hashType.toUpperCase(java.util.Locale.ROOT)) {
            case "MD5" -> "MD5";
            case "SHA1", "SHA-1" -> "SHA-1";
            case "SHA256", "SHA-256" -> "SHA-256";
            default -> null;
        };
        if (algorithm == null) {
            LOG.warn("未知账单摘要算法 {}，跳过校验", hashType);
            return;
        }
        String actual = HexFormat.of().formatHex(digest(content, algorithm));
        if (!actual.equalsIgnoreCase(hashValue.trim())) {
            throw new ChannelException("账单文件摘要不匹配 type=" + billType.label() + " expected=" + hashValue
                + " actual=" + actual, CHANNEL_CODE_HASH_MISMATCH, true);
        }
    }

    private static byte[] digest(byte[] content, String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm).digest(content);
        } catch (NoSuchAlgorithmException ex) {
            throw new ChannelException("JVM 不支持摘要算法 " + algorithm, "BILL_HASH_UNSUPPORTED", false, ex);
        }
    }

    /** 从 {@code download_url} 里取文件名；取不到就用"类型_日期.csv"，保证留存有可读名字。 */
    private static String fileNameOf(String downloadUrl, BillType billType, LocalDate billDate) {
        String path = URI.create(downloadUrl).getPath();
        String candidate = path == null ? "" : path.substring(path.lastIndexOf('/') + 1);
        String sanitized = candidate.replaceAll("[^A-Za-z0-9._-]", "");
        if (sanitized.isBlank() || sanitized.startsWith(".")) {
            return billType.name().toLowerCase(java.util.Locale.ROOT) + "_" + billDate + ".csv";
        }
        return sanitized.length() > 128 ? sanitized.substring(0, 128) : sanitized;
    }

    /** 供测试/诊断：元数据路径的可见形态。 */
    String metaPath(BillQuery query) {
        return buildMetaPath(query.billType(), query.billDate(), query.context());
    }
}
