package io.github.wxmc.application.port;

import java.time.Instant;
import java.util.Optional;

/**
 * 刷新令牌仓储端口（企划书 11.2：一次性使用 + 轮换，复用即撤销全家族）。
 */
public interface SessionRepository {

    void insert(RefreshToken token);

    /** 按哈希查令牌（不存明文）。 */
    Optional<RefreshToken> findByHash(String tokenHash);

    void markUsed(long id, Instant usedAt);

    /** 检测到重放：撤销整个家族。 */
    void revokeFamily(String familyId, String reason, Instant at);

    void revokeAllForUser(long userId, String reason, Instant at);

    /** 并发会话上限控制：踢掉最早的会话（同账号最多 3 个）。 */
    int countActiveFamilies(long userId, Instant now);

    Optional<String> findOldestActiveFamily(long userId, Instant now);

    /**
     * 刷新令牌。
     *
     * @param tokenHash SHA-256(token)，明文从不入库
     */
    record RefreshToken(long id, long userId, String tokenHash, String familyId, String ip, String userAgent,
                        Instant issuedAt, Instant expiresAt, Instant usedAt, boolean revoked, String revokeReason) {

        public boolean isUsable(Instant now) {
            return !revoked && usedAt == null && expiresAt.isAfter(now);
        }
    }
}
