package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.MpUserRepository;
import io.github.wxmc.domain.common.DomainException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcMpUserRepository} 集成测试（小程序用户首登幂等）。
 *
 * <p>关键语义：微信小程序首屏会并发发起多个请求，"首次登录"天然并发。
 * 幂等 upsert 必须让并发中的第二个请求返回同一个主键，而不是抛唯一键异常
 * （抛异常会变成用户首屏白屏，且微信侧会重试放大流量）。</p>
 */
class MpUserRepositoryTest extends RepositoryTestSupport {

    private static final String APP_ID = "wx0000000000000001";
    private static final String OPEN_ID = "oXyz-0123456789abcdef";

    private JdbcMpUserRepository repository() {
        return new JdbcMpUserRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    private MpUserRepository.MpUser newUser(String unionId, String businessId) {
        return new MpUserRepository.MpUser(0L, "0", APP_ID, OPEN_ID, unionId, businessId, null, null, null, null);
    }

    @Test
    @DisplayName("首次登录：插入新行并返回主键")
    void firstLoginInsertsNewUser() {
        JdbcMpUserRepository repository = repository();

        long id = repository.upsert(newUser("union-1", "member-1001"));

        assertThat(id).isPositive();
        MpUserRepository.MpUser stored = repository.findByAppIdAndOpenId(APP_ID, OPEN_ID).orElseThrow();
        assertThat(stored.id()).isEqualTo(id);
        assertThat(stored.openid()).isEqualTo(OPEN_ID);
        assertThat(stored.unionid()).isEqualTo("union-1");
        assertThat(stored.businessId()).isEqualTo("member-1001");
        assertThat(stored.createdAt()).isEqualTo(TestFixtures.NOW);
        assertThat(repository.findById(id)).isPresent();
        assertThat(repository.findByAppIdAndOpenId(APP_ID, "other-openid")).isEmpty();
    }

    @Test
    @DisplayName("重复（并发）登录：返回同一主键、不抛异常，且 unionid/businessId 被更新")
    void repeatedLoginReturnsSameIdAndUpdatesUnionId() {
        JdbcMpUserRepository repository = repository();

        long firstId = repository.upsert(newUser(null, "member-1001"));
        long secondId = repository.upsert(newUser("union-late", "member-1001"));
        long thirdId = repository.upsert(newUser("union-late", "member-2002"));

        assertThat(secondId).as("并发第二次登录必须拿到同一个 id").isEqualTo(firstId);
        assertThat(thirdId).isEqualTo(firstId);
        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM mp_user", Long.class)).isEqualTo(1L);
        MpUserRepository.MpUser stored = repository.findById(firstId).orElseThrow();
        assertThat(stored.unionid()).isEqualTo("union-late");
        assertThat(stored.businessId()).isEqualTo("member-2002");
    }

    @Test
    @DisplayName("id 已知时走 UPDATE 路径，不产生新行")
    void upsertWithKnownIdUpdatesInPlace() {
        JdbcMpUserRepository repository = repository();
        long id = repository.upsert(newUser("union-2", "member-1001"));
        MpUserRepository.MpUser existing = repository.findById(id).orElseThrow();

        long returnedId = repository.upsert(new MpUserRepository.MpUser(id, existing.tenantId(), APP_ID, OPEN_ID,
            "union-2", "member-3003", 1001L, 7L, existing.createdAt(), null));

        assertThat(returnedId).isEqualTo(id);
        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM mp_user", Long.class)).isEqualTo(1L);
        MpUserRepository.MpUser stored = repository.findById(id).orElseThrow();
        assertThat(stored.businessId()).isEqualTo("member-3003");
        assertThat(stored.merchantId()).isEqualTo(1001L);
        assertThat(stored.storeId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("参数校验：appid 或 openid 为空直接拒绝（否则唯一索引会放进脏数据）")
    void rejectsMissingIdentity() {
        JdbcMpUserRepository repository = repository();

        assertThatThrownBy(() -> repository.upsert(
            new MpUserRepository.MpUser(0L, "0", APP_ID, " ", null, null, null, null, null, null)))
            .isInstanceOf(DomainException.class);
        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM mp_user", Long.class)).isZero();
    }
}
