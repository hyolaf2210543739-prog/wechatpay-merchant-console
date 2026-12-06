package io.github.wxmc.application.fake;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 只提供"事务边界存在"这一语义的假事务管理器。
 *
 * <p>应用层关心的是"这段逻辑被包在事务里"，而不是 JDBC 的回滚；
 * 端口全部是内存 Fake，因此这里只需真实地走完 begin/commit/rollback，
 * 让 {@link TransactionTemplate#execute} 的返回值与异常传播行为跟生产一致。</p>
 */
public final class FakeTransactionManager extends AbstractPlatformTransactionManager {

    private static final long serialVersionUID = 1L;

    private int begun;
    private int committed;
    private int rolledBack;

    public static TransactionTemplate template() {
        return new TransactionTemplate(new FakeTransactionManager());
    }

    @Override
    protected Object doGetTransaction() {
        return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        begun++;
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
        committed++;
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
        rolledBack++;
    }

    public int begunCount() {
        return begun;
    }

    public int committedCount() {
        return committed;
    }

    public int rolledBackCount() {
        return rolledBack;
    }
}
