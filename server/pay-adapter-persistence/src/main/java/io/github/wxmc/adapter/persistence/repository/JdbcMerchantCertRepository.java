package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.domain.merchant.MerchantCert;
import io.github.wxmc.domain.security.SealedSecret;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * {@code merchant_cert} 的 JDBC 实现。
 *
 * <p><b>为什么私钥密文的三个部件要分别成列</b>：{@code private_key_cipher}（DEK 加密的私钥）、
 * {@code wrapped_dek}（被 KEK 包裹的 DEK）、{@code kek_id}（哪一代 KEK 包的）
 * 是 V1 DDL 的既定结构，也是"轮换 KEK 时只重写 wrapped_dek 而不动密文正文"的前提。
 * 本仓储只做搬运，绝不把三者拼成一条字符串塞进一列——那样轮换就得解密全部私钥。</p>
 *
 * <p>证书表没有 {@code version} 列：它的生命周期由状态机
 * （ACTIVE → ROTATING → RETIRED/EXPIRED）与唯一索引 {@code (merchant_id, serial_no)} 保证，
 * 不是靠乐观锁。写入的是"状态"而不是"金额与余额"，冲突的代价是后者不可比的。</p>
 */
@Repository
public class JdbcMerchantCertRepository extends AbstractJdbcRepository implements MerchantCertRepository {

    private static final String COLUMNS = "id, tenant_id, merchant_id, serial_no, private_key_cipher, wrapped_dek, "
        + "kek_id, key_version, algorithm, not_before, not_after, status, retired_at, created_at";

    private static final String INSERT_SQL = "INSERT INTO merchant_cert (tenant_id, merchant_id, serial_no, "
        + "private_key_cipher, wrapped_dek, kek_id, key_version, algorithm, not_before, not_after, status, "
        + "retired_at, created_at, updated_at) VALUES (:tenantId, :merchantId, :serialNo, :cipherText, :wrappedDek, "
        + ":kekId, :keyVersion, :algorithm, :notBefore, :notAfter, :status, :retiredAt, :createdAt, :updatedAt)";

    private static final String UPDATE_SQL = "UPDATE merchant_cert SET private_key_cipher = :cipherText, "
        + "wrapped_dek = :wrappedDek, kek_id = :kekId, key_version = :keyVersion, algorithm = :algorithm, "
        + "not_before = :notBefore, not_after = :notAfter, status = :status, retired_at = :retiredAt, "
        + "updated_at = :updatedAt WHERE id = :id";

    public JdbcMerchantCertRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    @Override
    public long insert(MerchantCert cert) {
        SealedSecret secret = cert.privateKeySecret();
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("tenantId", "0")
            .addValue("merchantId", cert.merchantId())
            .addValue("serialNo", cert.serialNo())
            .addValue("cipherText", secret.cipherText())
            .addValue("wrappedDek", secret.wrappedDek())
            .addValue("kekId", secret.kekId())
            .addValue("keyVersion", secret.keyVersion())
            .addValue("algorithm", secret.algorithm())
            .addValue("notBefore", UtcTimes.toDb(cert.notBefore()))
            .addValue("notAfter", UtcTimes.toDb(cert.notAfter()))
            .addValue("status", cert.status().name())
            .addValue("retiredAt", UtcTimes.toDb(cert.retiredAt()))
            .addValue("createdAt", UtcTimes.toDb(cert.createdAt()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
        KeyHolder keyHolder = new GeneratedKeyHolder();
        namedJdbc.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
        return requireGeneratedId(keyHolder);
    }

    @Override
    public boolean update(MerchantCert cert) {
        SealedSecret secret = cert.privateKeySecret();
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", cert.id())
            .addValue("cipherText", secret.cipherText())
            .addValue("wrappedDek", secret.wrappedDek())
            .addValue("kekId", secret.kekId())
            .addValue("keyVersion", secret.keyVersion())
            .addValue("algorithm", secret.algorithm())
            .addValue("notBefore", UtcTimes.toDb(cert.notBefore()))
            .addValue("notAfter", UtcTimes.toDb(cert.notAfter()))
            .addValue("status", cert.status().name())
            .addValue("retiredAt", UtcTimes.toDb(cert.retiredAt()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
        return namedJdbc.update(UPDATE_SQL, params) > 0;
    }

    @Override
    public Optional<MerchantCert> findById(long id) {
        return first(jdbc.query("SELECT " + COLUMNS + " FROM merchant_cert WHERE id = ?", this::mapRow, id));
    }

    @Override
    public Optional<MerchantCert> findActiveByMerchant(long merchantId) {
        // 每商户至多一张 ACTIVE：取最新一张，历史上若出现两张由定时轮换任务收敛
        return first(jdbc.query("SELECT " + COLUMNS + " FROM merchant_cert WHERE merchant_id = ? AND status = ? "
            + "ORDER BY id DESC LIMIT 1", this::mapRow, merchantId, MerchantCert.CertStatus.ACTIVE.name()));
    }

    @Override
    public List<MerchantCert> listByMerchant(long merchantId, boolean includeRetired) {
        if (includeRetired) {
            return jdbc.query("SELECT " + COLUMNS + " FROM merchant_cert WHERE merchant_id = ? ORDER BY id DESC",
                this::mapRow, merchantId);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM merchant_cert WHERE merchant_id = ? AND status <> ? "
                + "ORDER BY id DESC",
            this::mapRow, merchantId, MerchantCert.CertStatus.RETIRED.name());
    }

    @Override
    public List<MerchantCert> findExpiringBefore(Instant deadline) {
        return jdbc.query("SELECT " + COLUMNS + " FROM merchant_cert WHERE status IN (?, ?) AND not_after <= ? "
                + "ORDER BY not_after ASC",
            this::mapRow, MerchantCert.CertStatus.ACTIVE.name(), MerchantCert.CertStatus.ROTATING.name(),
            UtcTimes.toDb(deadline));
    }

    @Override
    public List<MerchantCert> findRotatingBefore(Instant deadline) {
        // deadline 语义：并存期截止时刻；not_after 已过或明显早于截止点的都该退役（保留只会让验签走错证书）
        return jdbc.query("SELECT " + COLUMNS + " FROM merchant_cert WHERE status = ? AND not_after <= ? "
                + "ORDER BY not_after ASC",
            this::mapRow, MerchantCert.CertStatus.ROTATING.name(), UtcTimes.toDb(deadline));
    }

    private MerchantCert mapRow(ResultSet rs, int rowNum) throws SQLException {
        return MerchantCert.builder()
            .id(rs.getLong("id"))
            .merchantId(rs.getLong("merchant_id"))
            .serialNo(rs.getString("serial_no"))
            .privateKeySecret(new SealedSecret(
                rs.getString("private_key_cipher"),
                rs.getString("wrapped_dek"),
                rs.getString("kek_id"),
                rs.getInt("key_version"),
                rs.getString("algorithm")))
            .notBefore(UtcTimes.readInstant(rs, "not_before"))
            .notAfter(UtcTimes.readInstant(rs, "not_after"))
            .status(MerchantCert.CertStatus.valueOf(rs.getString("status")))
            .retiredAt(UtcTimes.readInstant(rs, "retired_at"))
            .createdAt(UtcTimes.readInstant(rs, "created_at"))
            .build();
    }

    private static Optional<MerchantCert> first(List<MerchantCert> rows) {
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
}
