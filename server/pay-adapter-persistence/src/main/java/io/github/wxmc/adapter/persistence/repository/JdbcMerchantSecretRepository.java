package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.application.port.MerchantSecretRepository;
import io.github.wxmc.domain.security.SealedSecret;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 商户级密钥仓储（JDBC 实现）。
 *
 * <p>刻意不复用 {@code AbstractJdbcRepository}：这个仓储只有四个方法、
 * 只读写 {@code merchant} 表的两组列，直接写 SQL 比继承一层基类更容易审查。
 * 资金系统里"看得懂的 SQL"比"漂亮的抽象"更重要。</p>
 */
@Repository
public class JdbcMerchantSecretRepository implements MerchantSecretRepository {

    private static final String SELECT_API_V3_KEY = """
        SELECT api_v3_key_cipher, api_v3_key_wrapped_dek, api_v3_key_kek_id, api_v3_key_version
          FROM merchant WHERE id = ?
        """;
    private static final String SELECT_APP_SECRET = """
        SELECT app_secret_cipher, app_secret_wrapped_dek, app_secret_kek_id, app_secret_version
          FROM merchant WHERE id = ?
        """;
    private static final String UPDATE_API_V3_KEY = """
        UPDATE merchant
           SET api_v3_key_cipher = ?, api_v3_key_wrapped_dek = ?, api_v3_key_kek_id = ?,
               api_v3_key_version = ?, updated_at = CURRENT_TIMESTAMP(3)
         WHERE id = ?
        """;
    private static final String UPDATE_APP_SECRET = """
        UPDATE merchant
           SET app_secret_cipher = ?, app_secret_wrapped_dek = ?, app_secret_kek_id = ?,
               app_secret_version = ?, updated_at = CURRENT_TIMESTAMP(3)
         WHERE id = ?
        """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcMerchantSecretRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<SealedSecret> findApiV3Key(long merchantId) {
        return query(merchantId, SELECT_API_V3_KEY);
    }

    @Override
    public Optional<SealedSecret> findAppSecret(long merchantId) {
        return query(merchantId, SELECT_APP_SECRET);
    }

    @Override
    public void saveApiV3Key(long merchantId, SealedSecret sealed) {
        jdbcTemplate.update(UPDATE_API_V3_KEY, sealed.cipherText(), sealed.wrappedDek(), sealed.kekId(),
            sealed.keyVersion(), merchantId);
    }

    @Override
    public void saveAppSecret(long merchantId, SealedSecret sealed) {
        jdbcTemplate.update(UPDATE_APP_SECRET, sealed.cipherText(), sealed.wrappedDek(), sealed.kekId(),
            sealed.keyVersion(), merchantId);
    }

    private Optional<SealedSecret> query(long merchantId, String sql) {
        List<SealedSecret> rows = jdbcTemplate.query(sql, (rs, rowNum) -> {
            String cipher = rs.getString(1);
            if (cipher == null || cipher.isBlank()) {
                return null;
            }
            return new SealedSecret(cipher, rs.getString(2), rs.getString(3), rs.getInt(4),
                SealedSecret.ALG_AES_256_GCM);
        }, merchantId);
        return rows.stream().filter(java.util.Objects::nonNull).findFirst();
    }
}
