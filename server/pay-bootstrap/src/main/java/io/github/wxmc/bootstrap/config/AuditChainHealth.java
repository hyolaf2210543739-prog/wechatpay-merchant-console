package io.github.wxmc.bootstrap.config;

import io.github.wxmc.domain.audit.AuditHasher;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * 审计链健康状态的**快照持有者**。
 *
 * <p>为什么不在每次 Prometheus 抓取（15s 一次）时去校验整条链：
 * 校验要读上万条记录并逐条复算 SHA-256，把它放进抓取路径等于让监控把数据库打挂。
 * 这里由每日校验任务写入快照，指标只读结果——"慢检查的结果，快路径只读"。</p>
 */
@Component
public class AuditChainHealth {

    /** 1 = 断链（P0），0 = 正常。默认 0：尚未校验过不等于断链。 */
    private final AtomicLong broken = new AtomicLong(0);
    private final AtomicLong checkedCount = new AtomicLong(0);
    private final AtomicReference<Instant> lastCheckedAt = new AtomicReference<>();

    public void record(AuditHasher.ChainVerification verification) {
        broken.set(verification.valid() ? 0 : 1);
        checkedCount.set(verification.checkedCount());
        lastCheckedAt.set(Instant.now());
    }

    public long brokenFlag() {
        return broken.get();
    }

    public long checkedCount() {
        return checkedCount.get();
    }

    public Instant lastCheckedAt() {
        return lastCheckedAt.get();
    }
}
