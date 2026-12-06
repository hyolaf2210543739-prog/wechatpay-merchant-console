-- =============================================================================
-- V3 · 审计哈希链的链尾单行锁（企划书 13.5）
--
-- 问题：审计链的 append 必须"读链尾 → 算 hash → 插入 → 更新链尾"原子完成。
--   若两个事务同时读到同一个 last_hash，就会各自算出一条 prev_hash 相同的记录，
--   链从此分叉——分叉的链在事后校验里等价于"被篡改"，审计表直接失去证明力。
--
-- 为什么不用 `SELECT ... FOR UPDATE` 直接锁 audit_log 的最后一行：
--   * 空表时锁不到任何行，退化成本质上无锁；
--   * `ORDER BY id DESC LIMIT 1 FOR UPDATE` 在间隙锁语义下容易与插入互相阻塞，
--     高并发回调场景（审计写得很勤）会放大锁等待。
-- 所以单独用一行"链尾指针"表做串行化点：所有写审计的事务都先锁 id=1 这一行，
-- 因此天然串行；表只有一行，锁竞争面最小，也不受 audit_log 归档/分区影响。
-- =============================================================================

CREATE TABLE audit_chain_head (
    id         TINYINT      NOT NULL COMMENT '固定为 1：审计链链尾指针的单行主键',
    last_hash  CHAR(64)     NOT NULL COMMENT '链尾记录哈希；链为空时为 64 个 0（与 AuditHasher.GENESIS_HASH 一致）',
    updated_at DATETIME(3)  NOT NULL COMMENT '链尾更新时间（UTC）',
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='审计哈希链链尾（单行，用于并发追加串行化）';

-- REPEAT('0', 64) 与 AuditHasher.GENESIS_HASH 必须完全一致，否则第一条审计的
-- prev_hash 会对不上链首常量，日校验任务会误报断链。
INSERT INTO audit_chain_head (id, last_hash, updated_at)
VALUES (1, REPEAT('0', 64), UTC_TIMESTAMP(3));
