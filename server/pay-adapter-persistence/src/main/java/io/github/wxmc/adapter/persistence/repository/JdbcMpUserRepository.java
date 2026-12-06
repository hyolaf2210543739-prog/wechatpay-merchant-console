package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.MpUserRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code mp_user} 的 JDBC 实现。
 *
 * <p><b>为什么唯一性锚点是 {@code (appid, openid)} 而不是 openid</b>：openid 是"某个小程序内"
 * 的标识，同一个微信用户在不同小程序里拿到的 openid 完全不同。把 openid 当全局唯一
 * 会把两个真实用户认成一个人（订单归属错、数据越权），这是企划书 10.2 / 10.7 反复强调的坑。</p>
 *
 * <p><b>"并发首次登录"为什么不能靠先查后插</b>：微信小程序首屏会并发发起多个请求
 * （登录 + 用户信息 + 首页数据），"查不到就插"在两条并发请求之间必然撞唯一索引。
 * 这里采用"直接插、撞了再回查"的策略：唯一索引是仲裁者，撞键说明另一个请求已经建好了行，
 * 回查并覆盖 unionid 即可，<b>绝不把重复登录变成一次报错</b>。</p>
 *
 * <p><b>为什么 UPDATE 之后要回查而不是看影响行数</b>：MySQL 驱动默认返回"实际变更行数"，
 * 把同样的值再写一次会得到 0；用行数判断"是不是存在"会把一次幂等的重复登录误判成失败。</p>
 */
@Repository
public class JdbcMpUserRepository extends AbstractJdbcRepository implements MpUserRepository {

    private static final String COLUMNS = "id, tenant_id, appid, openid, unionid, business_id, merchant_id, store_id, "
        + "created_at, updated_at";

    private static final String INSERT_SQL = "INSERT INTO mp_user (tenant_id, appid, openid, unionid, business_id, "
        + "merchant_id, store_id, created_at, updated_at) VALUES (:tenantId, :appId, :openid, :unionid, "
        + ":businessId, :merchantId, :storeId, :createdAt, :updatedAt)";

    private static final String UPDATE_BY_ID_SQL = "UPDATE mp_user SET unionid = :unionid, "
        + "business_id = :businessId, merchant_id = :merchantId, store_id = :storeId, updated_at = :updatedAt "
        + "WHERE id = :id";

    private static final String UPDATE_BY_DIMENSION_SQL = "UPDATE mp_user SET unionid = :unionid, "
        + "business_id = :businessId, merchant_id = :merchantId, store_id = :storeId, updated_at = :updatedAt "
        + "WHERE appid = :appId AND openid = :openid";

    public JdbcMpUserRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    @Override
    public Optional<MpUser> findByAppIdAndOpenId(String appId, String openid) {
        List<MpUser> rows = jdbc.query("SELECT " + COLUMNS + " FROM mp_user WHERE appid = ? AND openid = ?",
            this::mapRow, appId, openid);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<MpUser> findById(long id) {
        List<MpUser> rows = jdbc.query("SELECT " + COLUMNS + " FROM mp_user WHERE id = ?", this::mapRow, id);
        return rows.stream().findFirst();
    }

    @Override
    @Transactional
    public long upsert(MpUser user) {
        requireIdentity(user);
        MapSqlParameterSource params = toParams(user);
        if (user.id() > 0) {
            namedJdbc.update(UPDATE_BY_ID_SQL, params);
            return user.id();
        }
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            namedJdbc.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
            return requireGeneratedId(keyHolder);
        } catch (DuplicateKeyException concurrentFirstLogin) {
            // 并发首登：另一个请求已建好这一行，覆盖可变字段后返回它的主键
            namedJdbc.update(UPDATE_BY_DIMENSION_SQL, params);
            return findByAppIdAndOpenId(user.appId(), user.openid())
                .map(MpUser::id)
                .orElseThrow(() -> new DomainException(ErrorCodes.INTERNAL_ERROR,
                    "小程序用户并发写入后回查失败: " + user.appId()));
        }
    }

    private MapSqlParameterSource toParams(MpUser user) {
        return new MapSqlParameterSource()
            .addValue("id", user.id())
            .addValue("tenantId", user.tenantId() == null ? "0" : user.tenantId())
            .addValue("appId", user.appId())
            .addValue("openid", user.openid())
            .addValue("unionid", blankToNull(user.unionid()))
            .addValue("businessId", blankToNull(user.businessId()))
            .addValue("merchantId", user.merchantId())
            .addValue("storeId", user.storeId())
            .addValue("createdAt", UtcTimes.toDb(user.createdAt() == null ? now() : user.createdAt()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
    }

    private static void requireIdentity(MpUser user) {
        if (user == null) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "小程序用户不能为空");
        }
        if (user.appId() == null || user.appId().isBlank() || user.openid() == null || user.openid().isBlank()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "appid 与 openid 都不能为空");
        }
    }

    private MpUser mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new MpUser(
            rs.getLong("id"),
            rs.getString("tenant_id"),
            rs.getString("appid"),
            rs.getString("openid"),
            rs.getString("unionid"),
            rs.getString("business_id"),
            UtcTimes.readNullableLong(rs, "merchant_id"),
            UtcTimes.readNullableLong(rs, "store_id"),
            UtcTimes.readInstant(rs, "created_at"),
            UtcTimes.readInstant(rs, "updated_at"));
    }
}
