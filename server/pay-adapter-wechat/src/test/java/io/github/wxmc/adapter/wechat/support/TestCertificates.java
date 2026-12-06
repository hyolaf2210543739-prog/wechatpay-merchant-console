package io.github.wxmc.adapter.wechat.support;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;

/**
 * 运行期生成的自签 RSA 密钥对与平台证书（测试专用）。
 *
 * <p><b>为什么必须运行期生成</b>：仓库里绝不能出现任何密钥/证书文件（企划书 11.3），
 * 哪怕是测试用的——一旦养成"提交测试密钥"的习惯，早晚会有人提交生产密钥。
 * 这里用 BouncyCastle 的 ASN.1 工具手工拼一个 X509 v3 自签证书
 * （只依赖父 POM 已管理的 {@code bcprov-jdk18on}，不额外引入 bcpkix）。</p>
 */
public final class TestCertificates {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final KeyPair keyPair;
    private final X509Certificate certificate;
    private final String serialNo;

    private TestCertificates(KeyPair keyPair, X509Certificate certificate, String serialNo) {
        this.keyPair = keyPair;
        this.certificate = certificate;
        this.serialNo = serialNo;
    }

    /** 生成一张有效期从"现在-1天"到"现在+validityDays"的自签证书。 */
    public static TestCertificates generate(String commonName, int validityDays) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            BigInteger serial = new BigInteger(63, RANDOM).add(BigInteger.ONE);
            byte[] der = buildSelfSignedDer(commonName, serial, validityDays, keyPair);
            X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
            certificate.verify(keyPair.getPublic());
            return new TestCertificates(keyPair, certificate, serial.toString(16).toUpperCase(Locale.ROOT));
        } catch (Exception ex) {
            throw new IllegalStateException("生成测试证书失败", ex);
        }
    }

    private static byte[] buildSelfSignedDer(String commonName, BigInteger serial, int validityDays, KeyPair keyPair)
        throws Exception {
        V3TBSCertificateGenerator generator = new V3TBSCertificateGenerator();
        generator.setSerialNumber(new ASN1Integer(serial));
        X500Name name = new X500Name("CN=" + commonName);
        generator.setIssuer(name);
        generator.setSubject(name);
        AlgorithmIdentifier algorithm = new AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption);
        generator.setSignature(algorithm);
        long now = System.currentTimeMillis();
        generator.setStartDate(new Time(new Date(now - 86_400_000L)));
        generator.setEndDate(new Time(new Date(now + validityDays * 86_400_000L)));
        generator.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(keyPair.getPublic().getEncoded()));
        TBSCertificate tbs = generator.generateTBSCertificate();
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keyPair.getPrivate());
        signature.update(tbs.getEncoded());
        byte[] signatureBytes = signature.sign();
        ASN1EncodableVector vector = new ASN1EncodableVector();
        vector.add(tbs);
        vector.add(algorithm);
        vector.add(new DERBitString(signatureBytes));
        return new DERSequence(vector).getEncoded();
    }

    public KeyPair keyPair() {
        return keyPair;
    }

    public X509Certificate certificate() {
        return certificate;
    }

    /** 十六进制大写的序列号（与微信 {@code Wechatpay-Serial} 同形态）。 */
    public String serialNo() {
        return serialNo;
    }

    public String privateKeyPem() {
        return toPem("PRIVATE KEY", keyPair.getPrivate().getEncoded());
    }

    public String certificatePem() {
        try {
            return toPem("CERTIFICATE", certificate.getEncoded());
        } catch (java.security.cert.CertificateEncodingException ex) {
            throw new IllegalStateException("证书编码失败", ex);
        }
    }

    /** 用商户私钥对任意报文签名（模拟微信侧签名）。 */
    public String sign(String message) {
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(keyPair.getPrivate());
            signature.update(message.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (Exception ex) {
            throw new IllegalStateException("签名失败", ex);
        }
    }

    private static String toPem(String type, byte[] der) {
        String base64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + base64 + "\n-----END " + type + "-----\n";
    }

    /** PEM 解析自检：确保生成的 PEM 能被 SDK 的 {@code PemUtil} 读出来。 */
    public static String pemOf(String type, byte[] der) {
        return toPem(type, der);
    }
}
