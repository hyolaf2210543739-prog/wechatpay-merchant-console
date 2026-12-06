package io.github.wxmc.adapter.persistence.config;

import io.github.wxmc.adapter.persistence.storage.LocalFileBillStorage;
import io.github.wxmc.application.port.BillStorage;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 账单原文件存储的装配。
 *
 * <p><b>为什么默认落在 {@code ./data/bills} 而不是对象存储</b>：企划书要求
 * "一台 4C8G + docker compose up 就能跑"。对象存储（OSS/S3/MinIO）是可选项，
 * 不该成为私有化部署的前置条件；本地磁盘 + 目录结构（yyyy/MM/dd）+ SHA256 留痕
 * 已经满足"事后复核、监管抽查"的取证需要。要换成对象存储时，只需换一个
 * {@link BillStorage} 实现，调用方（对账任务）零改动（端口隔离的价值）。</p>
 *
 * <p>目录必须挂载到持久卷：账单是审计证据，容器重建丢了就等于没有留痕。</p>
 */
@Configuration(proxyBeanMethods = false)
public class BillStorageConfiguration {

    @Bean
    public BillStorage billStorage(@Value("${wxmc.bill.dir:./data/bills}") String billDir, Clock clock) {
        return new LocalFileBillStorage(billDir, clock);
    }
}
