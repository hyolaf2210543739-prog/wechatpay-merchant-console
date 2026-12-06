package io.github.wxmc.adapter.wechat.support;

import io.github.wxmc.adapter.wechat.cert.PlatformCertificate;
import io.github.wxmc.adapter.wechat.cert.PlatformCertificateSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 可编程的证书来源替身：记录拉取次数、可切换返回内容、可模拟失败（测试专用）。
 *
 * <p>"未知序列号是否触发且只触发一次强制刷新"这类断言必须能数清楚拉取次数，
 * 所以次数计数是这个替身最重要的能力。</p>
 */
public final class FakeCertificateSource implements PlatformCertificateSource {

    private final AtomicInteger fetchCount = new AtomicInteger();
    private volatile Supplier<List<PlatformCertificate>> supplier;
    private volatile RuntimeException failure;

    public FakeCertificateSource(List<PlatformCertificate> certificates) {
        this.supplier = () -> certificates;
    }

    /** 每次拉取返回 {@code supplier} 的当前结果（用于"第二次刷新才出现新证书"的场景）。 */
    public FakeCertificateSource(Supplier<List<PlatformCertificate>> supplier) {
        this.supplier = supplier;
    }

    public FakeCertificateSource update(List<PlatformCertificate> certificates) {
        this.supplier = () -> certificates;
        return this;
    }

    public FakeCertificateSource failWith(RuntimeException exception) {
        this.failure = exception;
        return this;
    }

    public FakeCertificateSource recover() {
        this.failure = null;
        return this;
    }

    public int fetchCount() {
        return fetchCount.get();
    }

    public void resetCount() {
        fetchCount.set(0);
    }

    @Override
    public List<PlatformCertificate> fetchCertificates(long merchantId) {
        fetchCount.incrementAndGet();
        RuntimeException currentFailure = failure;
        if (currentFailure != null) {
            throw currentFailure;
        }
        return new ArrayList<>(supplier.get());
    }
}
