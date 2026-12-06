package io.github.wxmc.adapter.wechat.miniprogram;

/**
 * 小程序 AppSecret 提供端口（由 bootstrap 实现）。
 *
 * <p>AppSecret 是 L3 敏感数据（企划书 11.3），库里存的是信封加密后的密文；
 * 解密动作属于"密钥使用"，必须由 bootstrap 通过 {@code SecretCipher} 完成并记账。
 * 适配层只声明"我需要某个 appid 的明文 secret"，不关心它从哪来。</p>
 *
 * <p>实现方应自己做短时缓存 + 审计，且<b>不得</b>把 secret 写进日志。</p>
 */
@FunctionalInterface
public interface MiniProgramSecretProvider {

    /**
     * 取指定小程序的 AppSecret。
     *
     * @param appId 小程序 appid
     * @return 明文 secret（仅内存使用）
     * @throws io.github.wxmc.domain.channel.ChannelException 未配置该 appid 的 secret
     */
    String appSecretOf(String appId);
}
