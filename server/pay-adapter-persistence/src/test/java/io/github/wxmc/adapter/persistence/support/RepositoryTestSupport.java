package io.github.wxmc.adapter.persistence.support;

import io.github.wxmc.adapter.persistence.crypto.EnvelopeCipher;
import org.junit.jupiter.api.BeforeEach;

/**
 * 仓储集成测试基类：每个用例一个全新 H2 库 + 一个固定的信封加密器。
 *
 * <p>为什么用真实 JDBC 而不是 mock：仓储的价值全在 SQL 语义（唯一索引、行锁、
 * 乐观锁、游标分页、upsert 幂等），mock 掉的正是需要被验证的部分。</p>
 */
public abstract class RepositoryTestSupport {

    protected TestDatabase db;
    protected EnvelopeCipher cipher;

    @BeforeEach
    void setUpDatabase() {
        db = TestDatabase.create(getClass().getSimpleName());
        cipher = TestFixtures.cipher();
    }
}
