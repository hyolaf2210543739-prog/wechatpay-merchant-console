package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.SessionRepository;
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
 * {@code refresh_token} 的 JDBC 实现（刷新令牌一次性使用 + 轮换 + 重放即撤销全家族）。
 *
 * <p><b>为什么只存哈希</b>：刷新令牌等价于"长效密码"。库里存明文意味着一次数据库泄漏
 * 就等于所有会话被接管，而且泄漏是静默的（用户察觉不到）。存 SHA-256 后，
 * 攻击者拿到表也无法逆出一个可用的令牌（令牌本身是高熵随机串，彩虹表不适用）。</p>
 *
 * <p><b>为什么"重放即撤销全家族"要按 {@code family_id} 批量 UPDATE</b>：
 * 令牌轮换后旧令牌若被再次使用，说明它曾被第三方拿到（或本地被复制）。
 * 此时唯一安全的动作是把整条轮换链一次性作废，让真正的用户重新登录——
 * 只作废被重放的那一条，攻击者手里的新令牌依然有效。</p>
 */
@Repository
public class JdbcSessionRepository extends AbstractJdbcRepository implements SessionRepository {

    private static final String COLUMNS = "id, user_id, token_hash, family_id, ip, user_agent, issued_at, "
        + "expires_at, used_at, revoked, revoke_reason";

    /** 会话"仍有效"的判定：未撤销、未使用、未过期。三处查询共用，避免口径不一致。 */
    private static final String ACTIVE_PREDICATE = "revoked = 0 AND used_at IS NULL AND expires_at > ?";

    public JdbcSessionRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    @Override
    public void insert(RefreshToken token) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("userId", token.userId())
            .addValue("tokenHash", token.tokenHash())
            .addValue("familyId", token.familyId())
            .addValue("ip", token.ip())
            .addValue("userAgent", truncate(token.userAgent(), 255))
            .addValue("issuedAt", UtcTimes.toDb(token.issuedAt()))
            .addValue("expiresAt", UtcTimes.toDb(token.expiresAt()))
            .addValue("usedAt", UtcTimes.toDb(token.usedAt()))
            .addValue("revoked", token.revoked() ? 1 : 0)
            .addValue("revokeReason", token.revokeReason());
        KeyHolder keyHolder = new GeneratedKeyHolder();
        namedJdbc.update("INSERT INTO refresh_token (user_id, token_hash, family_id, ip, user_agent, issued_at, "
            + "expires_at, used_at, revoked, revoke_reason) VALUES (:userId, :tokenHash, :familyId, :ip, :userAgent, "
            + ":issuedAt, :expiresAt, :usedAt, :revoked, :revokeReason)", params, keyHolder, new String[] {"id"});
    }

    @Override
    public Optional<RefreshToken> findByHash(String tokenHash) {
        List<RefreshToken> rows = jdbc.query("SELECT " + COLUMNS + " FROM refresh_token WHERE token_hash = ?",
            this::mapRow, tokenHash);
        return rows.stream().findFirst();
    }

    @Override
    public void markUsed(long id, Instant usedAt) {
        jdbc.update("UPDATE refresh_token SET used_at = ? WHERE id = ? AND used_at IS NULL",
            UtcTimes.toDb(usedAt), id);
    }

    @Override
    public void revokeFamily(String familyId, String reason, Instant at) {
        jdbc.update("UPDATE refresh_token SET revoked = 1, revoke_reason = ? WHERE family_id = ? AND revoked = 0",
            truncate(reason, 64), familyId);
    }

    @Override
    public void revokeAllForUser(long userId, String reason, Instant at) {
        jdbc.update("UPDATE refresh_token SET revoked = 1, revoke_reason = ? WHERE user_id = ? AND revoked = 0",
            truncate(reason, 64), userId);
    }

    @Override
    public int countActiveFamilies(long userId, Instant now) {
        Long count = jdbc.queryForObject("SELECT COUNT(DISTINCT family_id) FROM refresh_token WHERE user_id = ? AND "
            + ACTIVE_PREDICATE, Long.class, userId, UtcTimes.toDb(now));
        return count == null ? 0 : count.intValue();
    }

    @Override
    public Optional<String> findOldestActiveFamily(long userId, Instant now) {
        List<String> rows = jdbc.queryForList("SELECT family_id FROM refresh_token WHERE user_id = ? AND "
                + ACTIVE_PREDICATE + " GROUP BY family_id ORDER BY MIN(issued_at) ASC, MIN(id) ASC LIMIT 1",
            String.class, userId, UtcTimes.toDb(now));
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    private RefreshToken mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new RefreshToken(
            rs.getLong("id"),
            rs.getLong("user_id"),
            rs.getString("token_hash"),
            rs.getString("family_id"),
            rs.getString("ip"),
            rs.getString("user_agent"),
            UtcTimes.readInstant(rs, "issued_at"),
            UtcTimes.readInstant(rs, "expires_at"),
            UtcTimes.readInstant(rs, "used_at"),
            rs.getBoolean("revoked"),
            rs.getString("revoke_reason"));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
