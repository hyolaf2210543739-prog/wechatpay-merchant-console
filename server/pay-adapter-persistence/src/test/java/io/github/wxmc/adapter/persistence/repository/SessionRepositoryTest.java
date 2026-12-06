package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.SessionRepository;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

/**
 * {@link JdbcSessionRepository} 集成测试（刷新令牌轮换与重放防护）。
 *
 * <p>令牌哈希与家族 id 都是定长 CHAR 列（64 / 32），因此测试里也构造等长的值：
 * 用短字符串会让"补空格"这一层隐式行为混进断言，掩盖真实的比较语义。</p>
 */
class SessionRepositoryTest extends RepositoryTestSupport {

    private static final long USER_ID = 5001L;

    private JdbcSessionRepository repository() {
        return new JdbcSessionRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    /** 构造 64 位令牌哈希（生产里是 SHA-256 十六进制）。 */
    private static String hash(String seed) {
        return (seed + "0".repeat(64)).substring(0, 64);
    }

    /** 构造 32 位家族 id（生产里是随机 UUID 去掉横线）。 */
    private static String family(String seed) {
        return (seed + "0".repeat(32)).substring(0, 32);
    }

    private SessionRepository.RefreshToken token(String tokenHash, String familyId, long userId) {
        return new SessionRepository.RefreshToken(0L, userId, tokenHash, familyId, "10.0.0.1", "JUnit-Agent",
            TestFixtures.NOW, TestFixtures.NOW.plus(Duration.ofDays(7)), null, false, null);
    }

    private SessionRepository.RefreshToken tokenWithWindow(String tokenHash, String familyId, long userId,
                                                           Duration issuedOffset, Duration expiresOffset) {
        return new SessionRepository.RefreshToken(0L, userId, tokenHash, familyId, null, null,
            TestFixtures.NOW.plus(issuedOffset), TestFixtures.NOW.plus(expiresOffset), null, false, null);
    }

    @Test
    @DisplayName("写入与按哈希查询：明文令牌不入库")
    void insertAndFindByHash() {
        JdbcSessionRepository repository = repository();
        String tokenHash = hash("token1");
        String familyId = family("fam1");
        repository.insert(token(tokenHash, familyId, USER_ID));

        SessionRepository.RefreshToken stored = repository.findByHash(tokenHash).orElseThrow();
        assertThat(stored.userId()).isEqualTo(USER_ID);
        assertThat(stored.familyId()).isEqualTo(familyId);
        assertThat(stored.isUsable(TestFixtures.NOW)).isTrue();
        assertThat(repository.findByHash(hash("missing"))).isEmpty();
    }

    @Test
    @DisplayName("一次性使用：markUsed 后同一令牌不可再用")
    void markUsedMakesTokenSingleUse() {
        JdbcSessionRepository repository = repository();
        String tokenHash = hash("token2");
        repository.insert(token(tokenHash, family("fam2"), USER_ID));

        repository.markUsed(repository.findByHash(tokenHash).orElseThrow().id(), TestFixtures.NOW);

        SessionRepository.RefreshToken used = repository.findByHash(tokenHash).orElseThrow();
        assertThat(used.usedAt()).isEqualTo(TestFixtures.NOW);
        assertThat(used.isUsable(TestFixtures.NOW)).isFalse();
    }

    @Test
    @DisplayName("重放即撤销全家族：同一 family 的令牌全部失效并记录原因")
    void revokeFamilyInvalidatesWholeFamily() {
        JdbcSessionRepository repository = repository();
        String reusedFamily = family("fam3");
        String otherFamily = family("other");
        repository.insert(token(hash("token3a"), reusedFamily, USER_ID));
        repository.insert(token(hash("token3b"), reusedFamily, USER_ID));
        repository.insert(token(hash("token3c"), otherFamily, USER_ID));

        repository.revokeFamily(reusedFamily, "token-reuse", TestFixtures.NOW);

        assertThat(repository.findByHash(hash("token3a")).orElseThrow().revoked()).isTrue();
        assertThat(repository.findByHash(hash("token3b")).orElseThrow().revokeReason()).isEqualTo("token-reuse");
        assertThat(repository.findByHash(hash("token3c")).orElseThrow().revoked())
            .as("其它家族不受影响").isFalse();
    }

    @Test
    @DisplayName("登出全端：revokeAllForUser 撤销该用户所有家族")
    void revokeAllForUser() {
        JdbcSessionRepository repository = repository();
        repository.insert(token(hash("token4a"), family("fam4a"), USER_ID));
        repository.insert(token(hash("token4b"), family("fam4b"), USER_ID));
        repository.insert(token(hash("token4c"), family("fam4c"), 6001L));

        repository.revokeAllForUser(USER_ID, "password-changed", TestFixtures.NOW);

        assertThat(repository.countActiveFamilies(USER_ID, TestFixtures.NOW)).isZero();
        assertThat(repository.countActiveFamilies(6001L, TestFixtures.NOW)).isEqualTo(1);
    }

    @Test
    @DisplayName("并发会话上限：统计活跃家族并找出最早创建的那个")
    void countsActiveFamiliesAndFindsOldest() {
        JdbcSessionRepository repository = repository();
        String oldestFamily = family("oldest");
        repository.insert(tokenWithWindow(hash("token5a"), oldestFamily, USER_ID,
            Duration.ofDays(-3), Duration.ofDays(4)));
        repository.insert(token(hash("token5b"), family("middle"), USER_ID));
        repository.insert(token(hash("token5c"), family("newest"), USER_ID));
        repository.insert(tokenWithWindow(hash("token5d"), family("expired"), USER_ID,
            Duration.ofDays(-10), Duration.ofDays(-1)));
        repository.insert(new SessionRepository.RefreshToken(0L, USER_ID, hash("token5e"), family("revoked"),
            null, null, TestFixtures.NOW, TestFixtures.NOW.plus(Duration.ofDays(1)), null, true, "logout"));

        assertThat(repository.countActiveFamilies(USER_ID, TestFixtures.NOW))
            .as("过期与已撤销的家族不计入").isEqualTo(3);
        assertThat(repository.findOldestActiveFamily(USER_ID, TestFixtures.NOW)).contains(oldestFamily);
        assertThat(repository.findOldestActiveFamily(6001L, TestFixtures.NOW)).isEmpty();
        assertThat(repository.countActiveFamilies(USER_ID, TestFixtures.NOW.plus(Duration.ofDays(30)))).isZero();
    }

    @Test
    @DisplayName("哈希唯一：同一 token_hash 不能写入两次")
    void tokenHashIsUnique() {
        JdbcSessionRepository repository = repository();
        repository.insert(token(hash("token6"), family("fam6"), USER_ID));

        assertThatThrownBy(() -> repository.insert(token(hash("token6"), family("fam6"), USER_ID)))
            .isInstanceOf(DuplicateKeyException.class);
        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM refresh_token", Long.class)).isEqualTo(1L);
    }
}
