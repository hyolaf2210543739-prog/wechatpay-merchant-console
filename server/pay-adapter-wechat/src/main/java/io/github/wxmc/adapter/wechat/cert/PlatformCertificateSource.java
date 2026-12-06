package io.github.wxmc.adapter.wechat.cert;

import java.util.List;

/**
 * 平台证书来源（唯一知道"怎么向微信要证书"的抽象）。
 *
 * <p>把"取证书"从 {@link PlatformCertManager} 里拆出来，是为了让缓存/刷新/告警这套
 * 与资金安全强相关的逻辑可以脱离网络单独测试：测试实现一个返回固定证书列表的
 * {@code PlatformCertificateSource} 即可，既不联网也不需要真实平台证书。</p>
 *
 * <p>实现必须<b>每次返回全量</b>（微信 {@code /v3/certificates} 就是全量），
 * 而不是增量：增量语义会在"漏掉一张证书"时导致验签间歇性失败，且难以发现。</p>
 */
@FunctionalInterface
public interface PlatformCertificateSource {

    /**
     * 拉取指定商户可见的全部平台证书。
     *
     * @param merchantId 本地商户主键（每个商户用自己的私钥签名去拉）
     * @return 非 null 列表，可能为空
     * @throws PlatformCertificateException 拉取失败（网络、解密、格式）
     */
    List<PlatformCertificate> fetchCertificates(long merchantId);
}
