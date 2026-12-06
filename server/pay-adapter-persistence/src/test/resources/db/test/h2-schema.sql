-- =============================================================================
-- H2 2.x 等价 Schema（MODE=MySQL, DATABASE_TO_LOWER=TRUE）——仅用于测试
--
-- 为什么要有这一份而不是让测试连 MySQL：
--   仓储层的价值全在 SQL 语义（唯一索引、行锁、乐观锁、游标分页、upsert），
--   而这些语义只有"真的执行一遍"才知道对不对；但单元测试不能依赖真实 MySQL
--   （CI 里没有、跑得慢、数据互相污染）。所以用 H2 的 MySQL 兼容模式承载同一份
--   表结构，把 SQL 的真实执行路径覆盖住。
--
-- 与 db/migration/V*__*.sql（V1 建表 + V4 加列）的一致性由 SchemaParityTest 守住：
--   表名集合、每张表的列名集合必须完全一致（只看结构与名字，不看类型）。
-- 类型映射规则：
--   DATETIME(3) → TIMESTAMP(3)   TINYINT(1) → TINYINT   MEDIUMTEXT/TEXT/JSON → CLOB
--   金额仍然 BIGINT（分），时间仍然 UTC，与生产库口径一致。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 1. 商户与门店
-- ---------------------------------------------------------------------------

CREATE TABLE merchant (
    id                   BIGINT        NOT NULL AUTO_INCREMENT,
    tenant_id            VARCHAR(32)   NOT NULL DEFAULT '0',
    merchant_no          VARCHAR(32)   NOT NULL,
    merchant_name        VARCHAR(64)   NOT NULL,
    merchant_type        VARCHAR(16)   NOT NULL,
    status               VARCHAR(16)   NOT NULL,
    parent_merchant_id   BIGINT        NULL,
    app_id               VARCHAR(32)   NULL,
    sub_app_id           VARCHAR(32)   NULL,
    sub_app_id_bound     TINYINT       NOT NULL DEFAULT 0,
    fee_rate_bp          INT           NOT NULL DEFAULT 60,
    contact_name         VARCHAR(64)   NULL,
    contact_phone_cipher VARBINARY(512) NULL,
    api_v3_key_cipher    CLOB          NULL,
    api_v3_key_wrapped_dek CLOB        NULL,
    api_v3_key_kek_id    VARCHAR(64)   NULL,
    api_v3_key_version   INT           NULL,
    app_secret_cipher    CLOB          NULL,
    app_secret_wrapped_dek CLOB        NULL,
    app_secret_kek_id    VARCHAR(64)   NULL,
    app_secret_version   INT           NULL,
    disabled_reason      VARCHAR(255)  NULL,
    version              INT           NOT NULL DEFAULT 0,
    created_at           TIMESTAMP(3)  NOT NULL,
    updated_at           TIMESTAMP(3)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_merchant_no UNIQUE (tenant_id, merchant_no)
);
CREATE INDEX idx_merchant_status ON merchant (status);
CREATE INDEX idx_merchant_parent ON merchant (parent_merchant_id);

CREATE TABLE store (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id    VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id  BIGINT       NOT NULL,
    store_code   VARCHAR(32)  NOT NULL,
    store_name   VARCHAR(64)  NOT NULL,
    status       VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    version      INT          NOT NULL DEFAULT 0,
    created_at   TIMESTAMP(3) NOT NULL,
    updated_at   TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_store_code UNIQUE (merchant_id, store_code)
);
CREATE INDEX idx_store_merchant ON store (merchant_id);

-- ---------------------------------------------------------------------------
-- 2. 证书与密钥
-- ---------------------------------------------------------------------------

CREATE TABLE merchant_cert (
    id                 BIGINT        NOT NULL AUTO_INCREMENT,
    tenant_id          VARCHAR(32)   NOT NULL DEFAULT '0',
    merchant_id        BIGINT        NOT NULL,
    serial_no          VARCHAR(64)   NOT NULL,
    private_key_cipher CLOB          NOT NULL,
    wrapped_dek        CLOB          NOT NULL,
    kek_id             VARCHAR(64)   NOT NULL,
    key_version        INT           NOT NULL DEFAULT 1,
    algorithm          VARCHAR(32)   NOT NULL DEFAULT 'AES-256-GCM',
    not_before         TIMESTAMP(3)  NOT NULL,
    not_after          TIMESTAMP(3)  NOT NULL,
    status             VARCHAR(16)   NOT NULL,
    retired_at         TIMESTAMP(3)  NULL,
    created_at         TIMESTAMP(3)  NOT NULL,
    updated_at         TIMESTAMP(3)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_cert_serial UNIQUE (merchant_id, serial_no)
);
CREATE INDEX idx_cert_expiry ON merchant_cert (status, not_after);

CREATE TABLE platform_cert (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    serial_no   VARCHAR(64)  NOT NULL,
    cert_pem    CLOB         NOT NULL,
    not_before  TIMESTAMP(3) NOT NULL,
    not_after   TIMESTAMP(3) NOT NULL,
    status      VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    fetched_at  TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_platform_cert_serial UNIQUE (serial_no)
);
CREATE INDEX idx_platform_cert_expiry ON platform_cert (status, not_after);

CREATE TABLE secret_audit (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    kek_id       VARCHAR(64)  NOT NULL,
    object_type  VARCHAR(32)  NOT NULL,
    object_id    VARCHAR(64)  NOT NULL,
    operation    VARCHAR(16)  NOT NULL,
    result       VARCHAR(16)  NOT NULL,
    actor_type   VARCHAR(16)  NOT NULL,
    actor_id     VARCHAR(64)  NOT NULL,
    trace_id     CHAR(32)     NOT NULL,
    created_at   TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX idx_secret_object ON secret_audit (object_type, object_id, created_at);

-- ---------------------------------------------------------------------------
-- 3. 支付单与状态流水
-- ---------------------------------------------------------------------------

CREATE TABLE payment_order (
    id                   BIGINT        NOT NULL AUTO_INCREMENT,
    tenant_id            VARCHAR(32)   NOT NULL DEFAULT '0',
    out_trade_no         VARCHAR(32)   NOT NULL,
    merchant_id          BIGINT        NOT NULL,
    store_id             BIGINT        NULL,
    app_id               VARCHAR(32)   NULL,
    sub_app_id           VARCHAR(32)   NULL,
    channel              VARCHAR(16)   NOT NULL DEFAULT 'WECHAT_PAY',
    pay_method           VARCHAR(16)   NOT NULL,
    amount               BIGINT        NOT NULL,
    paid_amount          BIGINT        NOT NULL DEFAULT 0,
    refunded_amount      BIGINT        NOT NULL DEFAULT 0,
    fee_amount           BIGINT        NOT NULL DEFAULT 0,
    fee_rate_bp          INT           NOT NULL,
    currency             CHAR(3)       NOT NULL DEFAULT 'CNY',
    status               VARCHAR(24)   NOT NULL,
    transaction_id       VARCHAR(64)   NULL,
    payer_open_id_cipher VARBINARY(512) NULL,
    description          VARCHAR(128)  NULL,
    attach               VARCHAR(128)  NULL,
    prepay_id            VARCHAR(128)  NULL,
    expire_at            TIMESTAMP(3)  NULL,
    paid_at              TIMESTAMP(3)  NULL,
    closed_at            TIMESTAMP(3)  NULL,
    close_reason         VARCHAR(255)  NULL,
    version              INT           NOT NULL DEFAULT 0,
    created_at           TIMESTAMP(3)  NOT NULL,
    updated_at           TIMESTAMP(3)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_out_trade_no UNIQUE (out_trade_no),
    CONSTRAINT uk_transaction_id UNIQUE (transaction_id)
);
CREATE INDEX idx_order_merchant_time ON payment_order (merchant_id, created_at);
CREATE INDEX idx_order_status_time ON payment_order (status, created_at);
CREATE INDEX idx_order_store_time ON payment_order (store_id, created_at);
CREATE INDEX idx_order_paid_at ON payment_order (paid_at);

CREATE TABLE order_state_log (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    order_id     BIGINT       NOT NULL,
    from_status  VARCHAR(24)  NOT NULL,
    to_status    VARCHAR(24)  NOT NULL,
    event        VARCHAR(32)  NOT NULL,
    source       VARCHAR(16)  NOT NULL,
    detail       VARCHAR(255) NULL,
    operator_id  VARCHAR(64)  NULL,
    trace_id     CHAR(32)     NULL,
    created_at   TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX idx_state_log_order ON order_state_log (order_id, id);
CREATE INDEX idx_state_log_time ON order_state_log (created_at);

CREATE TABLE refund_order (
    id                 BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id          VARCHAR(32)  NOT NULL DEFAULT '0',
    out_refund_no      VARCHAR(32)  NOT NULL,
    payment_order_id   BIGINT       NOT NULL,
    out_trade_no       VARCHAR(32)  NOT NULL,
    merchant_id        BIGINT       NOT NULL,
    store_id           BIGINT       NULL,
    amount             BIGINT       NOT NULL,
    status             VARCHAR(16)  NOT NULL,
    channel_refund_id  VARCHAR(64)  NULL,
    reason             VARCHAR(128) NULL,
    operator_id        VARCHAR(64)  NULL,
    requires_approval  TINYINT      NOT NULL DEFAULT 0,
    approved_by        VARCHAR(64)  NULL,
    approved_at        TIMESTAMP(3) NULL,
    failure_code       VARCHAR(64)  NULL,
    finished_at        TIMESTAMP(3) NULL,
    version            INT          NOT NULL DEFAULT 0,
    created_at         TIMESTAMP(3) NOT NULL,
    updated_at         TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_out_refund_no UNIQUE (out_refund_no)
);
CREATE INDEX idx_refund_order ON refund_order (payment_order_id);
CREATE INDEX idx_refund_status_time ON refund_order (status, created_at);
CREATE INDEX idx_refund_operator_time ON refund_order (operator_id, created_at);

CREATE TABLE notify_log (
    id              BIGINT        NOT NULL AUTO_INCREMENT,
    trace_id        CHAR(32)      NOT NULL,
    merchant_id     BIGINT        NOT NULL,
    dedup_key       VARCHAR(192)  NOT NULL,
    event_type      VARCHAR(64)   NOT NULL,
    out_trade_no    VARCHAR(32)   NULL,
    transaction_id  VARCHAR(64)   NULL,
    signature       VARCHAR(512)  NULL,
    raw_body_cipher VARBINARY(8192) NULL,
    decrypted_body  CLOB          NULL,
    signature_valid TINYINT       NOT NULL DEFAULT 0,
    process_result  VARCHAR(16)   NOT NULL DEFAULT 'PENDING',
    retry_count     INT           NOT NULL DEFAULT 0,
    cost_millis     BIGINT        NOT NULL DEFAULT 0,
    received_at     TIMESTAMP(3)  NOT NULL,
    processed_at    TIMESTAMP(3)  NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_notify_dedup UNIQUE (dedup_key)
);
CREATE INDEX idx_notify_pending ON notify_log (process_result, received_at);
CREATE INDEX idx_notify_merchant ON notify_log (merchant_id, received_at);

-- ---------------------------------------------------------------------------
-- 4. 对账
-- ---------------------------------------------------------------------------

CREATE TABLE reconcile_batch (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id         VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id       BIGINT       NOT NULL,
    bill_type         VARCHAR(16)  NOT NULL,
    bill_date         DATE         NOT NULL,
    file_hash         CHAR(64)     NULL,
    total_count       BIGINT       NOT NULL DEFAULT 0,
    total_amount      BIGINT       NOT NULL DEFAULT 0,
    status            VARCHAR(16)  NOT NULL,
    failure_reason    VARCHAR(255) NULL,
    created_at        TIMESTAMP(3) NOT NULL,
    finished_at       TIMESTAMP(3) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_batch_dim UNIQUE (merchant_id, bill_type, bill_date)
);
CREATE INDEX idx_batch_date ON reconcile_batch (bill_date, status);

CREATE TABLE reconcile_bill_file (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    batch_id      BIGINT       NOT NULL,
    file_name     VARCHAR(255) NOT NULL,
    storage_path  VARCHAR(512) NOT NULL,
    sha256        CHAR(64)     NOT NULL,
    size_bytes    BIGINT       NOT NULL,
    content_type  VARCHAR(64)  NOT NULL,
    created_at    TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_bill_file_batch UNIQUE (batch_id)
);

CREATE TABLE reconcile_staging (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    batch_id        BIGINT      NOT NULL,
    line_no         INT         NOT NULL,
    out_trade_no    VARCHAR(64) NULL,
    out_refund_no   VARCHAR(64) NULL,
    transaction_id  VARCHAR(64) NULL,
    amount          BIGINT      NOT NULL DEFAULT 0,
    refund_amount   BIGINT      NOT NULL DEFAULT 0,
    fee_amount      BIGINT      NOT NULL DEFAULT 0,
    trade_state     VARCHAR(32) NULL,
    trade_time      VARCHAR(32) NULL,
    PRIMARY KEY (id)
);
CREATE INDEX idx_staging_trade ON reconcile_staging (batch_id, out_trade_no);
CREATE INDEX idx_staging_refund ON reconcile_staging (batch_id, out_refund_no);

CREATE TABLE reconcile_detail (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    batch_id          BIGINT       NOT NULL,
    diff_code         VARCHAR(8)   NOT NULL,
    out_trade_no      VARCHAR(64)  NULL,
    out_refund_no     VARCHAR(64)  NULL,
    channel_txn_id    VARCHAR(64)  NULL,
    local_amount      BIGINT       NOT NULL DEFAULT 0,
    channel_amount    BIGINT       NOT NULL DEFAULT 0,
    amount_gap        BIGINT       NOT NULL DEFAULT 0,
    detail            VARCHAR(512) NULL,
    status            VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    asset_loss_risk   TINYINT      NOT NULL DEFAULT 0,
    handling_action   VARCHAR(32)  NULL,
    handled_by        VARCHAR(64)  NULL,
    handled_note      VARCHAR(512) NULL,
    attachment_path   VARCHAR(512) NULL,
    handled_at        TIMESTAMP(3) NULL,
    created_at        TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX idx_diff_batch_code ON reconcile_detail (batch_id, diff_code);
CREATE INDEX idx_diff_status ON reconcile_detail (status, asset_loss_risk);

-- ---------------------------------------------------------------------------
-- 5. 审计（哈希链 + 链尾单行锁）
-- ---------------------------------------------------------------------------

CREATE TABLE audit_log (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    trace_id      CHAR(32)     NOT NULL,
    actor_type    VARCHAR(16)  NOT NULL,
    actor_id      VARCHAR(64)  NOT NULL,
    action        VARCHAR(64)  NOT NULL,
    resource_type VARCHAR(32)  NOT NULL,
    resource_id   VARCHAR(64)  NULL,
    before_json   CLOB         NULL,
    after_json    CLOB         NULL,
    ip            VARCHAR(45)  NULL,
    user_agent    VARCHAR(255) NULL,
    result        VARCHAR(16)  NOT NULL,
    created_at    TIMESTAMP(3) NOT NULL,
    prev_hash     CHAR(64)     NULL,
    hash          CHAR(64)     NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX idx_actor_time ON audit_log (actor_id, created_at);
CREATE INDEX idx_resource ON audit_log (resource_type, resource_id);
CREATE INDEX idx_audit_time ON audit_log (created_at);
CREATE INDEX idx_audit_hash ON audit_log (hash);

CREATE TABLE audit_chain_head (
    id         TINYINT      NOT NULL,
    last_hash  CHAR(64)     NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id)
);

-- ---------------------------------------------------------------------------
-- 6. 报表
-- ---------------------------------------------------------------------------

CREATE TABLE report_daily (
    id                    BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id             VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id           BIGINT       NOT NULL,
    store_id              BIGINT       NULL,
    stat_date             DATE         NOT NULL,
    transaction_amount    BIGINT       NOT NULL DEFAULT 0,
    refund_amount         BIGINT       NOT NULL DEFAULT 0,
    fee_amount            BIGINT       NOT NULL DEFAULT 0,
    net_received_amount   BIGINT       NOT NULL DEFAULT 0,
    net_settlement_amount BIGINT       NOT NULL DEFAULT 0,
    order_count           BIGINT       NOT NULL DEFAULT 0,
    refund_count          BIGINT       NOT NULL DEFAULT 0,
    created_at            TIMESTAMP(3) NOT NULL,
    updated_at            TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_report_dim UNIQUE (merchant_id, store_id, stat_date)
);
CREATE INDEX idx_report_date ON report_daily (stat_date);

-- ---------------------------------------------------------------------------
-- 7. 权限与身份
-- ---------------------------------------------------------------------------

CREATE TABLE sys_user (
    id                   BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id            VARCHAR(32)  NOT NULL DEFAULT '0',
    username             VARCHAR(64)  NOT NULL,
    display_name         VARCHAR(64)  NOT NULL,
    password_hash        VARCHAR(255) NOT NULL,
    status               VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    mfa_enabled          TINYINT      NOT NULL DEFAULT 0,
    mfa_secret_cipher    CLOB         NULL,
    mfa_wrapped_dek      CLOB         NULL,
    kek_id               VARCHAR(64)  NULL,
    key_version          INT          NOT NULL DEFAULT 0,
    must_change_password TINYINT      NOT NULL DEFAULT 0,
    failed_attempts      INT          NOT NULL DEFAULT 0,
    locked_until         TIMESTAMP(3) NULL,
    last_login_at        TIMESTAMP(3) NULL,
    last_login_ip        VARCHAR(45)  NULL,
    created_at           TIMESTAMP(3) NOT NULL,
    updated_at           TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_username UNIQUE (username)
);

CREATE TABLE sys_role (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    role_code       VARCHAR(64)  NOT NULL,
    role_name       VARCHAR(64)  NOT NULL,
    description     VARCHAR(255) NULL,
    data_scope_type VARCHAR(16)  NOT NULL DEFAULT 'MERCHANT',
    created_at      TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_role_code UNIQUE (role_code)
);

CREATE TABLE sys_permission (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    permission_code VARCHAR(64) NOT NULL,
    label           VARCHAR(64) NOT NULL,
    module          VARCHAR(32) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_permission_code UNIQUE (permission_code)
);

CREATE TABLE sys_role_permission (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    role_id         BIGINT      NOT NULL,
    permission_code VARCHAR(64) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_role_permission UNIQUE (role_id, permission_code)
);

CREATE TABLE sys_user_role (
    id      BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_user_role UNIQUE (user_id, role_id)
);

CREATE TABLE sys_data_scope (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    role_id     BIGINT      NOT NULL,
    scope_type  VARCHAR(16) NOT NULL,
    merchant_id BIGINT      NULL,
    store_id    BIGINT      NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_data_scope UNIQUE (role_id, scope_type, merchant_id, store_id)
);
CREATE INDEX idx_scope_role ON sys_data_scope (role_id);

CREATE TABLE refresh_token (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    user_id       BIGINT       NOT NULL,
    token_hash    CHAR(64)     NOT NULL,
    family_id     CHAR(32)     NOT NULL,
    ip            VARCHAR(45)  NULL,
    user_agent    VARCHAR(255) NULL,
    issued_at     TIMESTAMP(3) NOT NULL,
    expires_at    TIMESTAMP(3) NOT NULL,
    used_at       TIMESTAMP(3) NULL,
    revoked       TINYINT      NOT NULL DEFAULT 0,
    revoke_reason VARCHAR(64)  NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_token_hash UNIQUE (token_hash)
);
CREATE INDEX idx_token_user ON refresh_token (user_id);
CREATE INDEX idx_token_family ON refresh_token (family_id);

-- ---------------------------------------------------------------------------
-- 8. 小程序用户与幂等记录
-- ---------------------------------------------------------------------------

CREATE TABLE mp_user (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id   VARCHAR(32)  NOT NULL DEFAULT '0',
    appid       VARCHAR(32)  NOT NULL,
    openid      VARCHAR(64)  NOT NULL,
    unionid     VARCHAR(64)  NULL,
    business_id VARCHAR(64)  NULL,
    merchant_id BIGINT       NULL,
    store_id    BIGINT       NULL,
    created_at  TIMESTAMP(3) NOT NULL,
    updated_at  TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_appid_openid UNIQUE (appid, openid)
);
CREATE INDEX idx_mp_unionid ON mp_user (unionid);

CREATE TABLE idempotency_record (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    idem_key        VARCHAR(128) NOT NULL,
    fingerprint     CHAR(64)     NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    response_status INT          NULL,
    response_body   CLOB         NULL,
    expires_at      TIMESTAMP(3) NOT NULL,
    created_at      TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_idem_key UNIQUE (idem_key)
);
CREATE INDEX idx_idem_expiry ON idempotency_record (expires_at);

-- ---------------------------------------------------------------------------
-- 9. P1 预留
-- ---------------------------------------------------------------------------

CREATE TABLE profit_sharing_receiver (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id     VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id   BIGINT       NOT NULL,
    receiver_type VARCHAR(16)  NOT NULL,
    account       VARCHAR(64)  NOT NULL,
    name          VARCHAR(128) NULL,
    ratio_bp      INT          NOT NULL DEFAULT 0,
    status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_at    TIMESTAMP(3) NOT NULL,
    updated_at    TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_receiver UNIQUE (merchant_id, account)
);

CREATE TABLE risk_rule (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    rule_code   VARCHAR(64)  NOT NULL,
    rule_name   VARCHAR(128) NOT NULL,
    expression  VARCHAR(512) NOT NULL,
    action      VARCHAR(16)  NOT NULL,
    enabled     TINYINT      NOT NULL DEFAULT 1,
    created_at  TIMESTAMP(3) NOT NULL,
    updated_at  TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_risk_rule UNIQUE (rule_code)
);

CREATE TABLE risk_hit (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    rule_code     VARCHAR(64)  NOT NULL,
    resource_type VARCHAR(32)  NOT NULL,
    resource_id   VARCHAR(64)  NOT NULL,
    action_taken  VARCHAR(16)  NOT NULL,
    detail        VARCHAR(512) NULL,
    created_at    TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX idx_risk_hit_resource ON risk_hit (resource_type, resource_id);
CREATE INDEX idx_risk_hit_time ON risk_hit (created_at);

-- ---------------------------------------------------------------------------
-- 基线数据（与 V2__seed_rbac.sql / V3__audit_chain_head.sql 的种子等价）
-- 测试需要"内置角色"存在，才能覆盖 RBAC 与数据范围装配。
-- ---------------------------------------------------------------------------

INSERT INTO sys_permission (id, permission_code, label, module) VALUES
    (1, 'order:read', '订单查看', 'order'),
    (2, 'order:fix', '订单人工处置', 'order'),
    (3, 'refund:create', '发起退款', 'refund'),
    (4, 'refund:approve', '退款复核', 'refund'),
    (5, 'merchant:read', '商户查看', 'merchant'),
    (6, 'merchant:manage', '商户维护', 'merchant'),
    (7, 'cert:manage', '证书管理', 'cert'),
    (8, 'reconcile:read', '对账查看', 'reconcile'),
    (9, 'reconcile:handle', '对账差异处理', 'reconcile'),
    (10, 'report:read', '报表查看', 'report'),
    (11, 'data:export', '数据导出', 'report'),
    (12, 'user:manage', '用户管理', 'system'),
    (13, 'role:manage', '角色与权限管理', 'system'),
    (14, 'audit:read', '审计日志查看', 'audit'),
    (15, 'config:manage', '系统配置', 'system');

INSERT INTO sys_role (id, role_code, role_name, description, data_scope_type, created_at) VALUES
    (1, 'SUPER_ADMIN', '超级管理员', '全部权限，数据范围全公司', 'ALL', TIMESTAMP '2026-01-01 00:00:00'),
    (2, 'FINANCE', '财务', '退款发起与复核、对账差异处理', 'MERCHANT', TIMESTAMP '2026-01-01 00:00:00'),
    (3, 'OPERATOR', '运营', '订单查看与人工处置', 'MERCHANT', TIMESTAMP '2026-01-01 00:00:00'),
    (4, 'AUDITOR', '审计', '只读：审计、对账、报表', 'ALL', TIMESTAMP '2026-01-01 00:00:00');

INSERT INTO sys_role_permission (role_id, permission_code)
SELECT 1, permission_code FROM sys_permission;

INSERT INTO sys_role_permission (role_id, permission_code)
SELECT 2, permission_code FROM sys_permission
WHERE permission_code IN ('order:read', 'refund:create', 'refund:approve', 'merchant:read',
                          'reconcile:read', 'reconcile:handle', 'report:read', 'data:export', 'audit:read');

INSERT INTO sys_role_permission (role_id, permission_code)
SELECT 3, permission_code FROM sys_permission
WHERE permission_code IN ('order:read', 'order:fix', 'refund:create', 'merchant:read', 'report:read');

INSERT INTO sys_role_permission (role_id, permission_code)
SELECT 4, permission_code FROM sys_permission
WHERE permission_code IN ('order:read', 'merchant:read', 'reconcile:read', 'report:read',
                          'audit:read', 'data:export');

INSERT INTO audit_chain_head (id, last_hash, updated_at)
VALUES (1, '0000000000000000000000000000000000000000000000000000000000000000',
        TIMESTAMP '2026-01-01 00:00:00');
