package io.github.wxmc.application.port;

import java.time.Instant;
import java.util.List;

/**
 * 平台证书只读视图端口（企划书 11.3：新旧并存验签 + 每日自动拉取）。
 *
 * <p>由渠道适配层实现（它才是平台证书的真正持有者），管理端只读展示与手动强刷，
 * 避免在数据库里再维护一份可能与渠道不一致的副本。</p>
 */
public interface PlatformCertPort {

    List<PlatformCertView> list();

    /** 立即刷新一次，返回刷新后的证书数量。 */
    int refreshNow();

    /**
     * 平台证书视图（公钥，不含私钥）。
     */
    record PlatformCertView(String serialNo, Instant notBefore, Instant notAfter, boolean usable) {
    }
}
