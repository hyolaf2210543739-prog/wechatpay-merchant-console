package io.github.wxmc.adapter.persistence.config;

import io.github.wxmc.adapter.persistence.crypto.EnvelopeCipher;
import io.github.wxmc.application.port.SecretCipher;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * 信封加密的装配（企划书 11.3）。
 *
 * <p><b>为什么 KEK 只从环境变量读、缺了就启动失败</b>：把密钥放进
 * {@code application.yml} 或代码常量，等于让它随仓库、镜像、日志、备份到处复制。
 * 环境变量是"部署期注入"的最小可行方案，也是迁移到云 KMS 时唯一需要改的一处。
 * 缺失时不提供默认值——一个"内置默认密钥"会让所有私有化部署共用同一把密钥，
 * 这类事故一旦发生无法补救（历史密文全部视为已泄漏）。</p>
 *
 * <p><b>版本号的用途</b>：{@code WXMC_KEK_VERSION} 指向当前用于加密的 KEK，
 * 旧版本通过 {@code WXMC_KEK_ID_<ver>} 保留，只用于解密历史密文。
 * 轮换流程因此是"加新版本 → 切当前版本 → 保留旧版本至少一个留存周期"，
 * 全程无需停机、无需重写密文正文。</p>
 */
@Configuration(proxyBeanMethods = false)
public class CryptoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(CryptoConfiguration.class);

    /** 版本号探测上限：足够覆盖多年轮换，同时避免无界扫描环境变量。 */
    private static final int MAX_KEK_VERSIONS = 16;

    @Bean
    public SecretCipher secretCipher(Environment environment) {
        Map<String, String> variables = new LinkedHashMap<>();
        collect(variables, environment, EnvelopeCipher.ENV_KEK);
        collect(variables, environment, EnvelopeCipher.ENV_KEK_VERSION);
        for (int version = 1; version <= MAX_KEK_VERSIONS; version++) {
            collect(variables, environment, EnvelopeCipher.ENV_KEK_ID_PREFIX + version);
        }
        EnvelopeCipher cipher = EnvelopeCipher.fromVariables(variables);
        // 只打印 KEK 标识与版本，绝不打密钥材料本身
        long historicalKeks = variables.keySet().stream()
            .filter(name -> name.startsWith(EnvelopeCipher.ENV_KEK_ID_PREFIX))
            .count();
        LOG.info("信封加密已启用，当前 KEK={}（版本 {}）；可用历史 KEK 数量={}",
            cipher.currentKekId(), cipher.currentKeyVersion(), historicalKeks);
        return cipher;
    }

    private static void collect(Map<String, String> target, Environment environment, String name) {
        String value = environment.getProperty(name);
        if (value != null && !value.isBlank()) {
            target.put(name, value);
        }
    }
}
