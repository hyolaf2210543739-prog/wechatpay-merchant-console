package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.MerchantSecretRepository;
import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 商户密钥维护（APIv3 密钥、小程序 AppSecret）。
 *
 * <p>三条纪律：</p>
 * <ol>
 *   <li>明文只在此方法内存在，立刻信封加密后落库，<b>不写日志、不进审计</b>（只记 kek_id 与版本）；</li>
 *   <li>APIv3 密钥必须恰好 32 字节——长度不对时回调将永远解不开，必须在写入时就拦；</li>
 *   <li>轮换时新旧密钥并存问题：微信 APIv3 密钥变更后旧报文立刻解不开，
 *       因此这里只允许"覆盖写入"，并在审计里记录版本号，便于事后定位是哪一次变更引发的解密失败。</li>
 * </ol>
 */
public class MerchantSecretApplicationService {

    /** 微信 APIv3 密钥固定 32 字节。 */
    private static final int API_V3_KEY_LENGTH = 32;

    private final MerchantRepository merchants;
    private final MerchantSecretRepository secrets;
    private final SecretCipher cipher;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final Clock clock;

    public MerchantSecretApplicationService(MerchantRepository merchants, MerchantSecretRepository secrets,
                                            SecretCipher cipher, AuditService audit, TransactionTemplate tx,
                                            Clock clock) {
        this.merchants = merchants;
        this.secrets = secrets;
        this.cipher = cipher;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
    }

    public void setApiV3Key(long merchantId, String apiV3Key, DataScope scope, AuditContext context) {
        Objects.requireNonNull(apiV3Key, "apiV3Key");
        scope.requireMerchantAccess(merchantId);
        if (apiV3Key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length != API_V3_KEY_LENGTH) {
            throw new DomainException(ErrorCodes.PARAM_INVALID,
                "APIv3 密钥必须恰好 " + API_V3_KEY_LENGTH + " 字节（在微信商户平台「账户中心-API安全」下载/设置）");
        }
        Merchant merchant = requireMerchant(merchantId);
        SealedSecret sealed = cipher.seal(apiV3Key);
        tx.executeWithoutResult(status -> secrets.saveApiV3Key(merchantId, sealed));
        auditSecretChange(context, merchant, "API_V3_KEY", sealed);
    }

    public void setAppSecret(long merchantId, String appSecret, DataScope scope, AuditContext context) {
        Objects.requireNonNull(appSecret, "appSecret");
        scope.requireMerchantAccess(merchantId);
        if (appSecret.length() < 16 || appSecret.length() > 128) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "AppSecret 长度不合法（16~128 字符）");
        }
        Merchant merchant = requireMerchant(merchantId);
        SealedSecret sealed = cipher.seal(appSecret);
        tx.executeWithoutResult(status -> secrets.saveAppSecret(merchantId, sealed));
        auditSecretChange(context, merchant, "APP_SECRET", sealed);
    }

    /** 是否已配置（不返回任何密文或明文，只回答"配没配"）。 */
    public Map<String, Boolean> status(long merchantId, DataScope scope) {
        scope.requireMerchantAccess(merchantId);
        requireMerchant(merchantId);
        return Map.of(
            "apiV3KeyConfigured", secrets.findApiV3Key(merchantId).isPresent(),
            "appSecretConfigured", secrets.findAppSecret(merchantId).isPresent());
    }

    private Merchant requireMerchant(long merchantId) {
        return merchants.findById(merchantId)
            .orElseThrow(() -> new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "商户不存在"));
    }

    /**
     * 审计只记"改了哪一类密钥 + KEK 与版本"，绝不记内容。
     */
    private void auditSecretChange(AuditContext context, Merchant merchant, String secretType, SealedSecret sealed) {
        audit.success(context, AuditAction.CONFIG_CHANGE, "MERCHANT_SECRET", merchant.merchantNo(),
            null, Map.of("secretType", secretType, "kekId", sealed.kekId(),
                "keyVersion", sealed.keyVersion(), "changedAt", clock.instant().toString()));
    }
}
