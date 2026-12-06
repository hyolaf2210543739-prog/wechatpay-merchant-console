package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.StoreRepository;
import io.github.wxmc.domain.store.Store;
import io.github.wxmc.domain.store.StoreStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * {@code store} 的 JDBC 实现。
 *
 * <p><b>为什么 {@code update} 的 SET 列表里没有 {@code store_code}</b>：编码是对外标识
 * （小程序切换、对账单筛选都在用），历史报表按它归档。允许 UPDATE 改编码，
 * 就等于允许"同一行数据在不同时间以两个名字出现在报表里"，而审计只能事后解释、不能自动修复。
 * 领域侧也没有改编码的方法，两处一起守住这条线。</p>
 *
 * <p><b>为什么列表排序是 {@code store_code, id} 而不是 {@code id}</b>：门店切换列表要稳定且
 * 可读——按主键排会让"新建的门店"总在最后，运维每次都要滚到底；按编码排则与业务侧
 * 看到的一致。追加 {@code id} 是为了抵消编码重复时的乱序（编码只在商户内唯一，
 * 但排序不应依赖唯一索引的实现细节）。</p>
 */
@Repository
public class JdbcStoreRepository extends AbstractJdbcRepository implements StoreRepository {

    private static final String COLUMNS = "id, tenant_id, merchant_id, store_code, store_name, status, version, "
        + "created_at, updated_at";

    private static final String INSERT_SQL = "INSERT INTO store (tenant_id, merchant_id, store_code, store_name, "
        + "status, version, created_at, updated_at) VALUES (:tenantId, :merchantId, :storeCode, :storeName, "
        + ":status, :version, :createdAt, :updatedAt)";

    private static final String UPDATE_SQL = "UPDATE store SET store_name = :storeName, status = :status, "
        + "version = version + 1, updated_at = :updatedAt WHERE id = :id AND version = :expectedVersion";

    public JdbcStoreRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    @Override
    public long insert(Store store) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("tenantId", store.tenantId())
            .addValue("merchantId", store.merchantId())
            .addValue("storeCode", store.storeCode())
            .addValue("storeName", store.storeName())
            .addValue("status", store.status().name())
            .addValue("version", store.version())
            .addValue("createdAt", UtcTimes.toDb(store.createdAt()))
            .addValue("updatedAt", UtcTimes.toDb(store.updatedAt()));
        KeyHolder keyHolder = new GeneratedKeyHolder();
        namedJdbc.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
        return requireGeneratedId(keyHolder);
    }

    @Override
    public boolean update(Store store) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", store.id())
            .addValue("expectedVersion", storedVersionFor(store.version()))
            .addValue("storeName", store.storeName())
            .addValue("status", store.status().name())
            .addValue("updatedAt", UtcTimes.toDb(now()));
        return namedJdbc.update(UPDATE_SQL, params) > 0;
    }

    @Override
    public Optional<Store> findById(long id) {
        return first(jdbc.query("SELECT " + COLUMNS + " FROM store WHERE id = ?", this::mapRow, id));
    }

    @Override
    public Optional<Store> findByMerchantIdAndCode(long merchantId, String storeCode) {
        return first(jdbc.query("SELECT " + COLUMNS + " FROM store WHERE merchant_id = ? AND store_code = ? "
            + "ORDER BY id ASC LIMIT 1", this::mapRow, merchantId, storeCode));
    }

    @Override
    public List<Store> listByMerchant(long merchantId, boolean includeDisabled, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM store WHERE merchant_id = ?"
            + (includeDisabled ? "" : " AND status <> ?")
            + " ORDER BY store_code ASC, id ASC LIMIT ?";
        int effectiveLimit = normalizeLimit(limit, 500);
        if (includeDisabled) {
            return jdbc.query(sql, this::mapRow, merchantId, effectiveLimit);
        }
        return jdbc.query(sql, this::mapRow, merchantId, StoreStatus.DISABLED.name(), effectiveLimit);
    }

    private Store mapRow(ResultSet rs, int rowNum) throws SQLException {
        return Store.builder()
            .id(rs.getLong("id"))
            .tenantId(rs.getString("tenant_id"))
            .merchantId(rs.getLong("merchant_id"))
            .storeCode(rs.getString("store_code"))
            .storeName(rs.getString("store_name"))
            .status(StoreStatus.valueOf(rs.getString("status")))
            .version(rs.getInt("version"))
            .createdAt(UtcTimes.readInstant(rs, "created_at"))
            .updatedAt(UtcTimes.readInstant(rs, "updated_at"))
            .build();
    }

    private static Optional<Store> first(List<Store> rows) {
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
}
