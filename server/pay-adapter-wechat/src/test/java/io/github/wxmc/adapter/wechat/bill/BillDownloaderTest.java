package io.github.wxmc.adapter.wechat.bill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.api.WechatApiCaller;
import io.github.wxmc.adapter.wechat.auth.WechatPaySigner;
import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.support.FakeCertificateSource;
import io.github.wxmc.adapter.wechat.support.MockWechatHttpClient;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.adapter.wechat.support.TestCertificates;
import io.github.wxmc.adapter.wechat.support.WechatTestFixtures;
import io.github.wxmc.domain.channel.BillQuery;
import io.github.wxmc.domain.channel.ChannelBillFile;
import io.github.wxmc.domain.channel.ChannelContext;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.merchant.MerchantType;
import io.github.wxmc.domain.reconcile.BillType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 账单下载测试：申请账单 → 下载 → 摘要校验 → 解析 → 完整性校验。
 *
 * <p>断言重点是"调用形态"：账单日期参数、服务商模式的 {@code sub_mchid}、
 * 资金账单在服务商模式下的专用路径、下载请求不带 Authorization 但走同一个受信任客户端。</p>
 */
class BillDownloaderTest {

    private static final TestCertificates MERCHANT = TestCertificates.generate("WXMC-MERCHANT", 365);
    private static final String DOWNLOAD_URL = "https://api.mch.weixin.qq.com/v3/billdownload/file?token=abc";
    private static final byte[] CSV = """
        交易时间,商户订单号,微信订单号,用户标识,交易状态,订单金额,退款金额,手续费
        2026-12-05 10:00:00,T20261205001,4200000001202612050001,oUpF8uMuAO,SUCCESS,100.00,0.00,0.60
        2026-12-05 11:00:00,T20261205002,4200000001202612050002,oUpF8uMuAO,SUCCESS,1.50,0.00,0.01
        总交易单数,应结订单总金额,退款总金额,手续费总金额
        2,101.50,0.00,0.61
        """.getBytes(StandardCharsets.UTF_8);

    private final MockWechatHttpClient http = new MockWechatHttpClient();
    private final MutableClock clock = MutableClock.at("2026-12-06T02:00:00Z");

    @Test
    @DisplayName("下载并解析交易账单：参数正确、摘要校验通过、原文件保留")
    void downloads_and_parses_trade_bill() {
        http.enqueueJson(metaJson("SHA256", sha256Hex(CSV)))
            .enqueueBytes(200, CSV, Map.of("Content-Type", "text/csv"));

        ChannelBillFile file = billDownloader().download(
            new BillQuery(normalContext(), BillType.TRADE, LocalDate.of(2026, 12, 5)));

        assertThat(file.billType()).isEqualTo(BillType.TRADE);
        assertThat(file.rows()).hasSize(2);
        assertThat(file.summary().totalCount()).isEqualTo(2);
        assertThat(file.summary().totalAmount().cents()).isEqualTo(10_150L);
        assertThat(file.content()).as("原文件字节必须原样保留，用于 SHA256 留存").isEqualTo(CSV);
        assertThat(file.fileName()).isEqualTo("file");
        assertThat(file.contentType()).isEqualTo("text/csv");

        String metaUrl = http.request(0).url();
        assertThat(metaUrl).contains("/v3/bill/tradebill").contains("bill_date=2026-12-05").contains("bill_type=ALL");
        assertThat(http.request(0).header("Authorization")).as("申请账单必须签名").isNotNull();
        assertThat(http.request(1).url()).isEqualTo(DOWNLOAD_URL);
        assertThat(http.request(1).header("Authorization")).as("下载地址是预签名 URL，不带 Authorization").isNull();
    }

    @Test
    @DisplayName("服务商模式：账单请求带 sub_mchid，资金账单走专用路径")
    void partner_mode_uses_partner_paths() {
        http.enqueueJson(metaJson("MD5", md5Hex(CSV)))
            .enqueueBytes(200, CSV, Map.of("Content-Type", "text/csv"));
        ChannelContext partner = new ChannelContext(WechatTestFixtures.MERCHANT_ID, "1900000109",
            MerchantType.SUB_MERCHANT, WechatTestFixtures.SERVICE_PROVIDER_NO, WechatTestFixtures.APP_ID,
            WechatTestFixtures.SUB_APP_ID);

        billDownloader().download(new BillQuery(partner, BillType.FUND, LocalDate.of(2026, 12, 5)));

        String url = http.request(0).url();
        assertThat(url).contains("/v3/bill/sub-merchant-fundflowbill")
            .contains("sub_mchid=1900000109")
            .contains("account_type=Basic");
    }

    @Test
    @DisplayName("文件摘要不匹配：判为可重试失败（防止用被截断的账单对账）")
    void hash_mismatch_is_retryable_failure() {
        http.enqueueJson(metaJson("SHA256", sha256Hex("other".getBytes(StandardCharsets.UTF_8))))
            .enqueueBytes(200, CSV, Map.of("Content-Type", "text/csv"));

        assertThatThrownBy(() -> billDownloader().download(
            new BillQuery(normalContext(), BillType.TRADE, LocalDate.of(2026, 12, 5))))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.channelCode()).isEqualTo("BILL_HASH_MISMATCH");
                assertThat(ex.retryable()).isTrue();
            });
    }

    @Test
    @DisplayName("缺少 download_url：判为元数据非法")
    void missing_download_url_is_rejected() {
        http.enqueueJson("{\"hash_type\":\"SHA256\"}");

        assertThatThrownBy(() -> billDownloader().download(
            new BillQuery(normalContext(), BillType.TRADE, LocalDate.of(2026, 12, 5))))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.channelCode()).isEqualTo("BILL_META_INVALID");
                assertThat(ex.retryable()).isTrue();
            });
    }

    @Test
    @DisplayName("文件下载 5xx：判为可重试")
    void download_server_error_is_retryable() {
        http.enqueueJson(metaJson("SHA256", sha256Hex(CSV))).enqueueStatus(503, "");

        assertThatThrownBy(() -> billDownloader().download(
            new BillQuery(normalContext(), BillType.REFUND, LocalDate.of(2026, 12, 5))))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.retryable()).isTrue();
                assertThat(ex.channelCode()).isEqualTo("BILL_DOWNLOAD_FAILED");
            });
    }

    @Test
    @DisplayName("汇总不一致的账单：下载成功后仍整批失败")
    void summary_mismatch_fails_download() {
        byte[] truncated = new String(CSV, StandardCharsets.UTF_8).replace("2,101.50", "3,101.50")
            .getBytes(StandardCharsets.UTF_8);
        http.enqueueJson(metaJson("SHA256", sha256Hex(truncated)))
            .enqueueBytes(200, truncated, Map.of("Content-Type", "text/csv"));

        assertThatThrownBy(() -> billDownloader().download(
            new BillQuery(normalContext(), BillType.TRADE, LocalDate.of(2026, 12, 5))))
            .isInstanceOf(BillParseException.class)
            .hasMessageContaining("笔数不一致");
    }

    @Test
    @DisplayName("没有摘要时只告警不失败（完整性由汇总行兜底）")
    void missing_hash_is_tolerated() {
        http.enqueueJson("{\"download_url\":\"" + DOWNLOAD_URL + "\"}")
            .enqueueBytes(200, CSV, Map.of("Content-Type", "text/csv"));

        ChannelBillFile file = billDownloader().download(
            new BillQuery(normalContext(), BillType.TRADE, LocalDate.of(2026, 12, 5)));

        assertThat(file.rows()).hasSize(2);
    }

    @Test
    @DisplayName("账单路径可见形态：普通模式不带 sub_mchid")
    void meta_path_for_normal_mode() {
        BillDownloader downloader = billDownloader();

        assertThat(downloader.metaPath(new BillQuery(normalContext(), BillType.TRADE,
            LocalDate.of(2026, 12, 5))))
            .isEqualTo("/v3/bill/tradebill?bill_date=2026-12-05&bill_type=ALL");
        assertThat(downloader.metaPath(new BillQuery(normalContext(), BillType.REFUND,
            LocalDate.of(2026, 12, 5))))
            .isEqualTo("/v3/bill/refundbill?bill_date=2026-12-05");
        assertThat(downloader.metaPath(new BillQuery(normalContext(), BillType.FUND,
            LocalDate.of(2026, 12, 5))))
            .isEqualTo("/v3/bill/fundflowbill?bill_date=2026-12-05&account_type=Basic");
    }

    private BillDownloader billDownloader() {
        PlatformCertManager certManager = WechatTestFixtures.certManager(new FakeCertificateSource(List.of()), clock);
        WechatPaySigner signer = WechatPaySigner.fromPrivateKeyPem(WechatTestFixtures.MERCHANT_NO,
            MERCHANT.serialNo(), MERCHANT.privateKeyPem());
        WechatPaySettings settings = WechatPaySettings.defaults();
        WechatApiCaller caller = new WechatApiCaller(WechatTestFixtures.MERCHANT_ID, http, signer, certManager,
            settings, clock);
        return new BillDownloader(caller, http, new BillCsvParser(), settings);
    }

    private static ChannelContext normalContext() {
        return new ChannelContext(WechatTestFixtures.MERCHANT_ID, WechatTestFixtures.MERCHANT_NO,
            MerchantType.NORMAL, null, WechatTestFixtures.APP_ID, null);
    }

    private static String metaJson(String hashType, String hashValue) {
        return "{\"hash_type\":\"" + hashType + "\",\"hash_value\":\"" + hashValue
            + "\",\"download_url\":\"" + DOWNLOAD_URL + "\"}";
    }

    private static String sha256Hex(byte[] content) {
        return HexFormat.of().formatHex(digest("SHA-256", content));
    }

    private static String md5Hex(byte[] content) {
        return HexFormat.of().formatHex(digest("MD5", content));
    }

    private static byte[] digest(String algorithm, byte[] content) {
        try {
            return MessageDigest.getInstance(algorithm).digest(content);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
