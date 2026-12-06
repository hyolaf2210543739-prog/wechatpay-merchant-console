package io.github.wxmc.adapter.wechat.cert;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wechat.pay.java.core.cipher.AeadAesCipher;
import com.wechat.pay.java.core.util.PemUtil;
import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.auth.WechatPayHeaders;
import io.github.wxmc.adapter.wechat.auth.WechatPaySigner;
import io.github.wxmc.adapter.wechat.credential.MerchantCredentialProvider;
import io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential;
import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.adapter.wechat.http.WechatHttpRequest;
import io.github.wxmc.adapter.wechat.http.WechatHttpResponse;
import io.github.wxmc.adapter.wechat.http.WechatHttpTransportException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通过 {@code GET /v3/certificates} 拉取平台证书（{@link PlatformCertificateSource} 的生产实现）。
 *
 * <p><b>协议要点</b>（这些都是"不按做就一定踩坑"的细节）：</p>
 * <ul>
 *   <li>返回体里的证书是<b>加密的</b>：{@code encrypt_certificate} 用 APIv3 密钥做
 *       {@code AEAD_AES_256_GCM} 解密，{@code associated_data} 通常是 {@code certificate}；</li>
 *   <li>解密后的内容是 PEM 文本，用 SDK 的 {@code PemUtil} 解析成 X509（不自己实现 base64 拼装）；</li>
 *   <li>请求本身要用商户私钥签名，所以"取证书"依赖"商户凭据"，两者顺序不能反。</li>
 * </ul>
 *
 * <p><b>为什么这里不校验响应签名</b>：拉平台证书是"信任链的起点"，
 * 此时还没有可用于验签的平台证书（鸡生蛋问题）。安全边界由 TLS + 我们自己的
 * 私钥签名 + 报文解密保证；微信官方 SDK 的 {@code CertificateDownloader} 也是同样的边界。</p>
 */
public final class WechatPlatformCertFetcher implements PlatformCertificateSource {

    private static final Logger LOG = LoggerFactory.getLogger(WechatPlatformCertFetcher.class);

    private static final String CERTIFICATES_PATH = "/v3/certificates";

    private final MerchantCredentialProvider credentialProvider;
    private final WechatHttpClient httpClient;
    private final WechatPaySettings settings;
    private final Clock clock;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public WechatPlatformCertFetcher(MerchantCredentialProvider credentialProvider, WechatHttpClient httpClient,
                                     WechatPaySettings settings, Clock clock) {
        this.credentialProvider = Objects.requireNonNull(credentialProvider, "credentialProvider");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public List<PlatformCertificate> fetchCertificates(long merchantId) {
        WechatMerchantCredential credential = credentialProvider.load(merchantId);
        WechatPaySigner signer = WechatPaySigner.fromPrivateKeyPem(credential.merchantNo(), credential.serialNo(),
            credential.privateKeyPem());
        String authorization = signer.authorizationHeader("GET", CERTIFICATES_PATH, "");
        WechatHttpResponse response;
        try {
            response = httpClient.execute(WechatHttpRequest.get(settings.apiBaseUrl() + CERTIFICATES_PATH,
                Map.of(
                    WechatPayHeaders.AUTHORIZATION, authorization,
                    WechatPayHeaders.ACCEPT, WechatPayHeaders.APPLICATION_JSON,
                    WechatPayHeaders.USER_AGENT, settings.userAgent())));
        } catch (WechatHttpTransportException ex) {
            throw new PlatformCertificateException(PlatformCertificateException.Reason.FETCH_FAILED,
                "拉取平台证书网络失败 merchantId=" + merchantId, ex.retryable(), ex);
        }
        if (!response.isSuccessful()) {
            boolean retryable = response.statusCode() >= 500 || response.statusCode() == 429;
            LOG.error("拉取平台证书失败 merchantId={} status={}", merchantId, response.statusCode());
            throw new PlatformCertificateException(PlatformCertificateException.Reason.FETCH_FAILED,
                "拉取平台证书失败 status=" + response.statusCode(), retryable);
        }
        return parseCertificates(merchantId, response.bodyAsString(), credential.apiV3Key());
    }

    private List<PlatformCertificate> parseCertificates(long merchantId, String body, String apiV3Key) {
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (IOException ex) {
            throw new PlatformCertificateException(PlatformCertificateException.Reason.FETCH_FAILED,
                "平台证书响应不是合法 JSON merchantId=" + merchantId, true, ex);
        }
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            throw new PlatformCertificateException(PlatformCertificateException.Reason.FETCH_FAILED,
                "平台证书响应缺少 data 数组 merchantId=" + merchantId, true);
        }
        AeadAesCipher cipher = new AeadAesCipher(apiV3Key.getBytes(StandardCharsets.UTF_8));
        List<PlatformCertificate> certificates = new ArrayList<>(data.size());
        for (JsonNode item : data) {
            certificates.add(parseOne(merchantId, item, cipher));
        }
        if (certificates.isEmpty()) {
            // 空列表比"没拉过"更危险：说明微信侧或我们的凭据有问题，不能静默当成成功。
            throw new PlatformCertificateException(PlatformCertificateException.Reason.FETCH_FAILED,
                "平台证书列表为空 merchantId=" + merchantId, true);
        }
        return certificates;
    }

    private PlatformCertificate parseOne(long merchantId, JsonNode item, AeadAesCipher cipher) {
        String serialNo = item.path("serial_no").asText("");
        JsonNode encrypted = item.path("encrypt_certificate");
        if (serialNo.isBlank() || encrypted.isMissingNode()) {
            throw new PlatformCertificateException(PlatformCertificateException.Reason.INVALID_CERTIFICATE,
                "平台证书条目缺少 serial_no 或 encrypt_certificate merchantId=" + merchantId, false);
        }
        String algorithm = encrypted.path("algorithm").asText("");
        if (!"AEAD_AES_256_GCM".equals(algorithm)) {
            throw new PlatformCertificateException(PlatformCertificateException.Reason.INVALID_CERTIFICATE,
                "不支持的证书加密算法: " + algorithm, false);
        }
        String plainPem;
        try {
            plainPem = cipher.decrypt(
                encrypted.path("associated_data").asText("").getBytes(StandardCharsets.UTF_8),
                encrypted.path("nonce").asText("").getBytes(StandardCharsets.UTF_8),
                Base64.getDecoder().decode(encrypted.path("ciphertext").asText("")));
        } catch (RuntimeException ex) {
            throw new PlatformCertificateException(PlatformCertificateException.Reason.INVALID_CERTIFICATE,
                "平台证书解密失败（APIv3 密钥可能不正确）serial=" + serialNo, false, ex);
        }
        X509Certificate x509;
        try {
            x509 = PemUtil.loadX509FromString(plainPem);
        } catch (RuntimeException ex) {
            throw new PlatformCertificateException(PlatformCertificateException.Reason.INVALID_CERTIFICATE,
                "平台证书 PEM 解析失败 serial=" + serialNo, false, ex);
        }
        PlatformCertificate certificate = new PlatformCertificate(serialNo, x509);
        if (!certificate.matchesSerial(certificate.certificateSerialHex())) {
            // 声明序列号与证书自身序列号不一致，属于"报文/证书被动过"的信号，直接拒绝。
            throw new PlatformCertificateException(PlatformCertificateException.Reason.INVALID_CERTIFICATE,
                "平台证书序列号不一致 declared=" + serialNo + " actual=" + certificate.certificateSerialHex(), false);
        }
        LOG.info("已获取平台证书 merchantId={} serial={} notAfter={}", merchantId, serialNo, certificate.notAfter());
        return certificate;
    }
}
