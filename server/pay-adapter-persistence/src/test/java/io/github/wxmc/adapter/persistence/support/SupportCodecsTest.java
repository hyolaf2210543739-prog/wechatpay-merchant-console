package io.github.wxmc.adapter.persistence.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 支撑工具类测试：游标编解码、密文编解码、UTC 时间映射。
 *
 * <p>这三处是"所有仓储共用"的地基，出错的后果不是某个功能坏掉，
 * 而是分页错乱、密文解不开、时间整体偏移——都是排查成本极高的系统性问题。</p>
 */
class SupportCodecsTest {

    @Test
    @DisplayName("游标：编码后不透明、解码可还原，明文数字与空值被兼容")
    void cursorRoundTrip() {
        String cursor = CursorCodec.encode(1024L);

        assertThat(cursor).doesNotContain("1024");
        assertThat(CursorCodec.decode(cursor)).isEqualTo(1024L);
        assertThat(CursorCodec.decode("1024")).as("兼容手工排查时贴进来的明文数字").isEqualTo(1024L);
        assertThat(CursorCodec.decode(null)).isNull();
        assertThat(CursorCodec.decode("  ")).isNull();
        assertThat(CursorCodec.encode(null)).isNull();
    }

    @Test
    @DisplayName("游标：非法内容抛 PARAM_INVALID，而不是静默当成从头开始")
    void cursorRejectsGarbage() {
        assertThatThrownBy(() -> CursorCodec.decode("!!!not-base64!!!"))
            .isInstanceOf(DomainException.class)
            .satisfies(thrown -> assertThat(((DomainException) thrown).code()).isEqualTo(ErrorCodes.PARAM_INVALID));
        assertThatThrownBy(() -> CursorCodec.decode("bm90LWEtY3Vyc29y"))
            .isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("游标分页：limit 规整与'多取一条'截断逻辑")
    void cursorPageHelpers() {
        assertThat(CursorCodec.normalizeLimit(0)).isEqualTo(CursorCodec.DEFAULT_PAGE_SIZE);
        assertThat(CursorCodec.normalizeLimit(-5)).isEqualTo(CursorCodec.DEFAULT_PAGE_SIZE);
        assertThat(CursorCodec.normalizeLimit(10_000)).isEqualTo(CursorCodec.MAX_PAGE_SIZE);

        CursorPage<Long> lastPage = CursorCodec.page(List.of(5L, 4L), 2, Long::longValue);
        assertThat(lastPage.items()).containsExactly(5L, 4L);
        assertThat(lastPage.nextCursor()).isNull();
        assertThat(lastPage.hasMore()).isFalse();

        CursorPage<Long> hasMore = CursorCodec.page(List.of(5L, 4L, 3L), 2, Long::longValue);
        assertThat(hasMore.items()).containsExactly(5L, 4L);
        assertThat(CursorCodec.decode(hasMore.nextCursor())).isEqualTo(4L);
        assertThat(hasMore.hasMore()).isTrue();
    }

    @Test
    @DisplayName("密文编解码：五部件完整往返，空值与损坏数据分别处理")
    void sealedSecretCodecRoundTrip() {
        SealedSecret original = TestFixtures.cipher().seal("private-key");

        SealedSecret decoded = SealedSecretCodec.decode(SealedSecretCodec.encode(original));

        assertThat(decoded).isEqualTo(original);
        assertThat(TestFixtures.cipher().open(decoded)).isEqualTo("private-key");
        // encode(null) 现在明确拒绝（调用方负责写 NULL），避免"返回 null 数组"的隐患
        assertThatThrownBy(() -> SealedSecretCodec.encode(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(SealedSecretCodec.decode(null)).isNull();
        assertThat(SealedSecretCodec.decode(new byte[0])).isNull();
    }

    @Test
    @DisplayName("密文编解码：截断或格式不符时报 SECRET_DECRYPT_FAILED")
    void sealedSecretCodecRejectsCorruption() {
        byte[] truncated = "v1|kek-v1|1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] unknownFormat = "v9|kek-v1|1|AES-256-GCM|aa|bb".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] badVersion = "v1|kek-v1|abc|AES-256-GCM|aa|bb".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        for (byte[] corrupted : new byte[][] {truncated, unknownFormat, badVersion}) {
            assertThatThrownBy(() -> SealedSecretCodec.decode(corrupted))
                .isInstanceOf(DomainException.class)
                .satisfies(thrown -> assertThat(((DomainException) thrown).code())
                    .isEqualTo(ErrorCodes.SECRET_DECRYPT_FAILED));
        }
    }

    @Test
    @DisplayName("UTC 时间映射：Instant → LocalDateTime(UTC) 并截断到毫秒，null 安全")
    void utcTimesMapping() {
        Instant instant = Instant.parse("2026-12-06T04:00:00.123456789Z");

        LocalDateTime db = UtcTimes.toDb(instant);

        assertThat(db).isEqualTo(LocalDateTime.of(2026, 12, 6, 4, 0, 0, 123_000_000));
        assertThat(UtcTimes.fromDb(db)).isEqualTo(Instant.parse("2026-12-06T04:00:00.123Z"));
        assertThat(UtcTimes.toDb(null)).isNull();
        assertThat(UtcTimes.fromDb(null)).isNull();
    }

    @Test
    @DisplayName("键集迭代器：分批取全量、不足一批即结束、非法批大小被拒")
    void keysetBatchIteratorPagesToEnd() {
        List<Long> source = List.of(1L, 2L, 3L, 4L, 5L);
        KeysetBatchIterator<Long> iterator = new KeysetBatchIterator<>(0L, 2, Long::longValue,
            lastId -> source.stream().filter(value -> value > lastId).limit(2).toList());

        assertThat(iterator).toIterable().containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThatThrownBy(() -> new KeysetBatchIterator<Long>(0L, 0, Long::longValue, lastId -> List.of()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("动态条件拼装：空集合产生恒假条件，可选集合被忽略")
    void sqlWhereBuildsSafeConditions() {
        SqlWhere scope = SqlWhere.create().andIn("merchant_id", "merchantIds", List.of());
        assertThat(scope.sql()).contains("1 = 0");

        SqlWhere optional = SqlWhere.create().andInOptional("status", "statuses", List.of());
        assertThat(optional.isEmpty()).isTrue();
        assertThat(optional.sql()).isEmpty();

        SqlWhere combined = SqlWhere.create()
            .andEq("merchant_id", "merchantId", 1001L)
            .andEnum("status", "status", io.github.wxmc.domain.order.OrderStatus.PAID)
            .andAtLeast("created_at", "from", TestFixtures.NOW)
            .andBefore("created_at", "to", null)
            .andBefore("id", "cursorId", null);
        assertThat(combined.sql()).isEqualTo(
            " WHERE merchant_id = :merchantId AND status = :status AND created_at >= :from");
        assertThat(combined.params().getValue("status")).isEqualTo("PAID");
    }
}
