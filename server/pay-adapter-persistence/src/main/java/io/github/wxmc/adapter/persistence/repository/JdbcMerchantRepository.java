package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.SealedSecretCodec;
import io.github.wxmc.adapter.persistence.support.SqlWhere;
import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantStatus;
import io.github.wxmc.domain.merchant.MerchantType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * {@code merchant} 的 JDBC 实现。
 *
 * <p><b>为什么 UPDATE 里没有 {@code contact_phone_cipher}</b>：联系人手机号是 L3 敏感字段，
 * 只应该由"改手机号"这一个动作改写（它还要连带写审计）。如果把它放进通用 UPDATE 的
 * 参数里，任何一次"顺手更新商户名"都可能因为领域对象不携带手机号而把密文覆盖成 NULL——
 * 这种"字段被静默清空"的故障极难在代码评审里发现。因此手机号单独走
 * {@link #updateContactPhone(long, String)}，读写都经过 {@link SecretCipher}。</p>
 *
 * <p><b>为什么 {@code findByMerchantNo} 不带 tenant_id 条件</b>：端口签名里没有租户参数。
 * 单租户部署（16.3 的默认形态）下 {@code merchant_no} 语义上唯一；多租户上线前
 * 需要把租户从会话传入并改这个签名——这是已知的、有意的技术债，写在报告里而不是偷偷加个 {@code tenant_id = '0'}。</p>
 */
@Repository
public class JdbcMerchantRepository extends AbstractJdbcRepository implements MerchantRepository {

    private static final String COLUMNS = "id, tenant_id, merchant_no, merchant_name, merchant_type, status, "
        + "parent_merchant_id, app_id, sub_app_id, sub_app_id_bound, fee_rate_bp, contact_name, disabled_reason, "
        + "version, created_at, updated_at";

    private static final String INSERT_SQL = "INSERT INTO merchant (tenant_id, merchant_no, merchant_name, "
        + "merchant_type, status, parent_merchant_id, app_id, sub_app_id, sub_app_id_bound, fee_rate_bp, "
        + "contact_name, contact_phone_cipher, disabled_reason, version, created_at, updated_at) VALUES "
        + "(:tenantId, :merchantNo, :merchantName, :merchantType, :status, :parentMerchantId, :appId, :subAppId, "
        + ":subAppIdBound, :feeRateBp, :contactName, NULL, :disabledReason, :version, :createdAt, :updatedAt)";

    private static final String UPDATE_SQL = "UPDATE merchant SET merchant_name = :merchantName, "
        + "merchant_type = :merchantType, status = :status, parent_merchant_id = :parentMerchantId, "
        + "app_id = :appId, sub_app_id = :subAppId, sub_app_id_bound = :subAppIdBound, fee_rate_bp = :feeRateBp, "
        + "contact_name = :contactName, disabled_reason = :disabledReason, version = version + 1, "
        + "updated_at = :updatedAt WHERE id = :id AND version = :expectedVersion";

    private final SecretCipher secretCipher;

    public JdbcMerchantRepository(DataSource dataSource, Clock clock, SecretCipher secretCipher) {
        super(dataSource, clock);
        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");
    }

    @Override
    public long insert(Merchant merchant) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("tenantId", merchant.tenantId())
            .addValue("merchantNo", merchant.merchantNo())
            .addValue("merchantName", merchant.name())
            .addValue("merchantType", merchant.type().name())
            .addValue("status", merchant.status().name())
            .addValue("parentMerchantId", merchant.parentMerchantId())
            .addValue("appId", merchant.appId())
            .addValue("subAppId", merchant.subAppId())
            .addValue("subAppIdBound", merchant.subAppIdBound() ? 1 : 0)
            .addValue("feeRateBp", merchant.feeRateBp())
            .addValue("contactName", merchant.contactName())
            .addValue("disabledReason", merchant.disabledReason())
            .addValue("version", merchant.version())
            .addValue("createdAt", UtcTimes.toDb(merchant.createdAt()))
            .addValue("updatedAt", UtcTimes.toDb(merchant.updatedAt()));
        KeyHolder keyHolder = new GeneratedKeyHolder();
        namedJdbc.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
        return requireGeneratedId(keyHolder);
    }

    @Override
    public boolean update(Merchant merchant) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", merchant.id())
            .addValue("expectedVersion", storedVersionFor(merchant.version()))
            .addValue("merchantName", merchant.name())
            .addValue("merchantType", merchant.type().name())
            .addValue("status", merchant.status().name())
            .addValue("parentMerchantId", merchant.parentMerchantId())
            .addValue("appId", merchant.appId())
            .addValue("subAppId", merchant.subAppId())
            .addValue("subAppIdBound", merchant.subAppIdBound() ? 1 : 0)
            .addValue("feeRateBp", merchant.feeRateBp())
            .addValue("contactName", merchant.contactName())
            .addValue("disabledReason", merchant.disabledReason())
            .addValue("updatedAt", UtcTimes.toDb(now()));
        return namedJdbc.update(UPDATE_SQL, params) > 0;
    }

    @Override
    public Optional<Merchant> findById(long id) {
        return first(jdbc.query("SELECT " + COLUMNS + " FROM merchant WHERE id = ?", this::mapRow, id));
    }

    @Override
    public Optional<Merchant> findByMerchantNo(String merchantNo) {
        return first(jdbc.query("SELECT " + COLUMNS + " FROM merchant WHERE merchant_no = ? ORDER BY id ASC LIMIT 1",
            this::mapRow, merchantNo));
    }

    @Override
    public Optional<Merchant> findByIdForUpdate(long id) {
        return first(jdbc.query("SELECT " + COLUMNS + " FROM merchant WHERE id = ? FOR UPDATE", this::mapRow, id));
    }

    @Override
    public List<Merchant> findByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        SqlWhere where = SqlWhere.create().andIn("id", "ids", ids);
        return namedJdbc.query("SELECT " + COLUMNS + " FROM merchant" + where.sql() + " ORDER BY id ASC",
            where.params(), this::mapRow);
    }

    @Override
    public List<Merchant> list(boolean allMerchants, List<Long> merchantIds, int limit) {
        if (!allMerchants && (merchantIds == null || merchantIds.isEmpty())) {
            return List.of();
        }
        SqlWhere where = SqlWhere.create();
        if (!allMerchants) {
            where.andIn("id", "merchantIds", merchantIds);
        }
        where.params().addValue("limit", normalizeLimit(limit, 500));
        return namedJdbc.query("SELECT " + COLUMNS + " FROM merchant" + where.sql() + " ORDER BY id DESC LIMIT :limit",
            where.params(), this::mapRow);
    }

    @Override
    public List<Merchant> findAllActive() {
        return jdbc.query("SELECT " + COLUMNS + " FROM merchant WHERE status = ? ORDER BY id ASC",
            this::mapRow, MerchantStatus.ACTIVE.name());
    }

    // ------------------------------------------------------------------
    // L3 敏感字段：联系人手机号（VARBINARY 存信封加密密文）
    // ------------------------------------------------------------------

    /**
     * 读取联系人手机号明文（仅用于"商户详情"这类需要展示脱敏值的场景，展示前再脱敏）。
     *
     * <p>领域聚合不持有手机号是有意的：手机号只在需要它的那一处被解开，
     * 不会随着商户对象在内存里到处流转。</p>
     */
    public Optional<String> findContactPhone(long merchantId) {
        List<byte[]> rows = jdbc.queryForList("SELECT contact_phone_cipher FROM merchant WHERE id = ?",
            byte[].class, merchantId);
        if (rows.isEmpty() || rows.get(0) == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(secretCipher.open(SealedSecretCodec.decode(rows.get(0))));
    }

    /** 写入联系人手机号（信封加密后落 VARBINARY）。 */
    public boolean updateContactPhone(long merchantId, String plainPhone) {
        byte[] cipher = plainPhone == null ? null : SealedSecretCodec.encode(secretCipher.seal(plainPhone));
        return jdbc.update("UPDATE merchant SET contact_phone_cipher = ?, updated_at = ? WHERE id = ?",
            cipher, UtcTimes.toDb(now()), merchantId) > 0;
    }

    // ------------------------------------------------------------------
    // 行映射
    // ------------------------------------------------------------------

    private Merchant mapRow(ResultSet rs, int rowNum) throws SQLException {
        return Merchant.builder()
            .id(rs.getLong("id"))
            .tenantId(rs.getString("tenant_id"))
            .merchantNo(rs.getString("merchant_no"))
            .name(rs.getString("merchant_name"))
            .type(MerchantType.valueOf(rs.getString("merchant_type")))
            .status(MerchantStatus.valueOf(rs.getString("status")))
            .parentMerchantId(UtcTimes.readNullableLong(rs, "parent_merchant_id"))
            .appId(rs.getString("app_id"))
            .subAppId(rs.getString("sub_app_id"))
            .subAppIdBound(rs.getBoolean("sub_app_id_bound"))
            .feeRateBp(rs.getInt("fee_rate_bp"))
            .contactName(rs.getString("contact_name"))
            .disabledReason(rs.getString("disabled_reason"))
            .version(rs.getInt("version"))
            .createdAt(UtcTimes.readInstant(rs, "created_at"))
            .updatedAt(UtcTimes.readInstant(rs, "updated_at"))
            .build();
    }

    private static Optional<Merchant> first(List<Merchant> rows) {
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
}
