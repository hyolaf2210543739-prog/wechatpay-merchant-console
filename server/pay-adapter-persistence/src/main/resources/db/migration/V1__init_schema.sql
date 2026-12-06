-- =============================================================================
-- 微信支付多商户管理后台 · 初始化 Schema (MySQL 8.0 / InnoDB)
--
-- 设计约定（对应企划书 7.1 / 13.5 / 附录 B）：
--   1. 金额一律 BIGINT 存"分"，字段名以 _amount 结尾；全库无 DECIMAL/FLOAT 金额。
--   2. 时间一律 DATETIME(3)、UTC 存储；展示时由前端按 Asia/Shanghai 转换。
--   3. 所有业务表带 tenant_id（单租户默认 '0'），为 SaaS 版预留（16.3）。
--   4. 主键 BIGINT AUTO_INCREMENT；幂等锚点（out_trade_no / out_refund_no / dedup_key）
--      一律唯一索引 —— 这是四道闸中的第一道。
--   5. 状态、类型字段用 VARCHAR 存枚举名，便于跨版本兼容与人工排查；
--      取值范围由应用层枚举约束（DDL 侧不做 ENUM，避免加值时锁表）。
--   6. 审计表只允许 INSERT（应用账号无 UPDATE/DELETE 权限，见 deploy/mysql-init.sql）。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 1. 商户与门店
-- ---------------------------------------------------------------------------

CREATE TABLE merchant (
    id                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    tenant_id           VARCHAR(32)  NOT NULL DEFAULT '0' COMMENT '租户（单租户默认 0）',
    merchant_no         VARCHAR(32)  NOT NULL COMMENT '微信商户号 mchid / sub_mchid',
    merchant_name       VARCHAR(64)  NOT NULL COMMENT '商户名称',
    merchant_type       VARCHAR(16)  NOT NULL COMMENT 'NORMAL / SERVICE_PROVIDER / SUB_MERCHANT',
    status              VARCHAR(16)  NOT NULL COMMENT 'PENDING / ACTIVE / DISABLED / EXPIRED',
    parent_merchant_id  BIGINT       NULL COMMENT '特约商户所属服务商',
    app_id              VARCHAR(32)  NULL COMMENT '该商户号绑定的 appid',
    sub_app_id          VARCHAR(32)  NULL COMMENT '特约商户小程序 appid',
    sub_app_id_bound    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT 'sub_appid 授权绑定是否完成',
    fee_rate_bp         INT          NOT NULL DEFAULT 60 COMMENT '费率（基点，60 = 0.6%）',
    contact_name        VARCHAR(64)  NULL COMMENT '联系人',
    contact_phone_cipher VARBINARY(512) NULL COMMENT '联系人手机号（字段级 AES-GCM 密文，L3）',
    disabled_reason     VARCHAR(255) NULL COMMENT '停用原因',
    version             INT          NOT NULL DEFAULT 0 COMMENT '乐观锁',
    created_at          DATETIME(3)  NOT NULL,
    updated_at          DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_merchant_no (tenant_id, merchant_no),
    KEY idx_merchant_status (status),
    KEY idx_merchant_parent (parent_merchant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商户主档';

CREATE TABLE store (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id    VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id  BIGINT       NOT NULL COMMENT '所属商户',
    store_code   VARCHAR(32)  NOT NULL COMMENT '门店编码（业务侧唯一）',
    store_name   VARCHAR(64)  NOT NULL,
    status       VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    version      INT          NOT NULL DEFAULT 0,
    created_at   DATETIME(3)  NOT NULL,
    updated_at   DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_store_code (merchant_id, store_code),
    KEY idx_store_merchant (merchant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='门店（数据权限与业绩归属维度）';

-- ---------------------------------------------------------------------------
-- 2. 证书与密钥（信封加密，企划书 11.3）
-- ---------------------------------------------------------------------------

CREATE TABLE merchant_cert (
    id                 BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id          VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id        BIGINT       NOT NULL,
    serial_no          VARCHAR(64)  NOT NULL COMMENT '证书序列号（Wechatpay-Serial）',
    private_key_cipher MEDIUMTEXT   NOT NULL COMMENT '商户私钥密文（Base64，AES-256-GCM）',
    wrapped_dek        TEXT         NOT NULL COMMENT '被 KEK 包裹的 DEK',
    kek_id             VARCHAR(64)  NOT NULL COMMENT 'KEK 标识（支持多版本并存）',
    key_version        INT          NOT NULL DEFAULT 1,
    algorithm          VARCHAR(32)  NOT NULL DEFAULT 'AES-256-GCM',
    not_before         DATETIME(3)  NOT NULL,
    not_after          DATETIME(3)  NOT NULL,
    status             VARCHAR(16)  NOT NULL COMMENT 'ACTIVE / ROTATING / EXPIRED / RETIRED',
    retired_at         DATETIME(3)  NULL,
    created_at         DATETIME(3)  NOT NULL,
    updated_at         DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_cert_serial (merchant_id, serial_no),
    KEY idx_cert_expiry (status, not_after)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商户 API 证书与私钥密文';

CREATE TABLE platform_cert (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    serial_no   VARCHAR(64)  NOT NULL COMMENT '微信平台证书序列号',
    cert_pem    TEXT         NOT NULL COMMENT '平台证书（公钥，明文存储，仅用于验签，L3）',
    not_before  DATETIME(3)  NOT NULL,
    not_after   DATETIME(3)  NOT NULL,
    status      VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    fetched_at  DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_platform_cert_serial (serial_no),
    KEY idx_platform_cert_expiry (status, not_after)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='微信平台证书缓存（新旧并存验签）';

CREATE TABLE secret_audit (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    kek_id       VARCHAR(64)  NOT NULL,
    object_type  VARCHAR(32)  NOT NULL COMMENT 'MERCHANT_KEY / APIV3_KEY / APP_SECRET / MFA_SECRET',
    object_id    VARCHAR(64)  NOT NULL,
    operation    VARCHAR(16)  NOT NULL COMMENT 'SEAL / OPEN',
    result       VARCHAR(16)  NOT NULL,
    actor_type   VARCHAR(16)  NOT NULL,
    actor_id     VARCHAR(64)  NOT NULL,
    trace_id     CHAR(32)     NOT NULL,
    created_at   DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_secret_object (object_type, object_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='密钥解密审计（独立限流，防解密预言机）';

-- ---------------------------------------------------------------------------
-- 3. 支付单与状态流水（企划书 7.1 / 7.2 / 13.6）
-- ---------------------------------------------------------------------------

CREATE TABLE payment_order (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id       VARCHAR(32)  NOT NULL DEFAULT '0',
    out_trade_no    VARCHAR(32)  NOT NULL COMMENT '商户订单号（幂等锚点）',
    merchant_id     BIGINT       NOT NULL,
    store_id        BIGINT       NULL,
    app_id          VARCHAR(32)  NULL COMMENT '发起支付的 appid',
    sub_app_id      VARCHAR(32)  NULL,
    channel         VARCHAR(16)  NOT NULL DEFAULT 'WECHAT_PAY',
    pay_method      VARCHAR(16)  NOT NULL COMMENT 'JSAPI / NATIVE / H5 / APP',
    amount          BIGINT       NOT NULL COMMENT '订单金额（分）',
    paid_amount     BIGINT       NOT NULL DEFAULT 0 COMMENT '实付金额（分）',
    refunded_amount BIGINT       NOT NULL DEFAULT 0 COMMENT '累计退款（分），不变式 ≤ paid_amount',
    fee_amount      BIGINT       NOT NULL DEFAULT 0 COMMENT '手续费（分），逐笔计算后存储',
    fee_rate_bp     INT          NOT NULL COMMENT '成交时费率快照（基点）',
    currency        CHAR(3)      NOT NULL DEFAULT 'CNY',
    status          VARCHAR(24)  NOT NULL COMMENT 'CREATED/PAYING/PAID/REFUNDING/PARTIAL_REFUNDED/REFUNDED/CLOSED/PAY_FAILED',
    transaction_id  VARCHAR(64)  NULL COMMENT '微信支付订单号',
    payer_open_id_cipher VARBINARY(512) NULL COMMENT '付款人 openid（字段级密文，L3）',
    description     VARCHAR(128) NULL,
    attach          VARCHAR(128) NULL,
    prepay_id       VARCHAR(128) NULL COMMENT '当前 prepay_id（2 小时有效，禁并发复用）',
    expire_at       DATETIME(3)  NULL COMMENT '订单过期时间',
    paid_at         DATETIME(3)  NULL,
    closed_at       DATETIME(3)  NULL,
    close_reason    VARCHAR(255) NULL,
    version         INT          NOT NULL DEFAULT 0,
    created_at      DATETIME(3)  NOT NULL,
    updated_at      DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_out_trade_no (out_trade_no),
    UNIQUE KEY uk_transaction_id (transaction_id),
    KEY idx_order_merchant_time (merchant_id, created_at),
    KEY idx_order_status_time (status, created_at),
    KEY idx_order_store_time (store_id, created_at),
    KEY idx_order_paid_at (paid_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='支付单';

CREATE TABLE order_state_log (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    order_id     BIGINT       NOT NULL,
    from_status  VARCHAR(24)  NOT NULL,
    to_status    VARCHAR(24)  NOT NULL,
    event        VARCHAR(32)  NOT NULL,
    source       VARCHAR(16)  NOT NULL COMMENT 'CALLBACK / QUERY / MANUAL / RECONCILE',
    detail       VARCHAR(255) NULL,
    operator_id  VARCHAR(64)  NULL COMMENT '人工操作为空时表示系统行为',
    trace_id     CHAR(32)     NULL,
    created_at   DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_state_log_order (order_id, id),
    KEY idx_state_log_time (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='订单状态变迁流水（禁止 UPDATE/DELETE）';

CREATE TABLE refund_order (
    id                 BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id          VARCHAR(32)  NOT NULL DEFAULT '0',
    out_refund_no      VARCHAR(32)  NOT NULL COMMENT '商户退款单号（幂等锚点）',
    payment_order_id   BIGINT       NOT NULL,
    out_trade_no       VARCHAR(32)  NOT NULL,
    merchant_id        BIGINT       NOT NULL,
    store_id           BIGINT       NULL,
    amount             BIGINT       NOT NULL COMMENT '退款金额（分）',
    status             VARCHAR(16)  NOT NULL COMMENT 'CREATED/PROCESSING/SUCCESS/FAILED',
    channel_refund_id  VARCHAR(64)  NULL COMMENT '微信退款单号',
    reason             VARCHAR(128) NULL,
    operator_id        VARCHAR(64)  NULL,
    requires_approval  TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '大额或非工作时间需双人复核',
    approved_by        VARCHAR(64)  NULL COMMENT '复核人（不得与发起人相同）',
    approved_at        DATETIME(3)  NULL,
    failure_code       VARCHAR(64)  NULL,
    finished_at        DATETIME(3)  NULL,
    version            INT          NOT NULL DEFAULT 0,
    created_at         DATETIME(3)  NOT NULL,
    updated_at         DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_out_refund_no (out_refund_no),
    KEY idx_refund_order (payment_order_id),
    KEY idx_refund_status_time (status, created_at),
    KEY idx_refund_operator_time (operator_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='退款单（与支付单 1:N）';

CREATE TABLE notify_log (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    trace_id        CHAR(32)     NOT NULL,
    merchant_id     BIGINT       NOT NULL,
    dedup_key       VARCHAR(192) NOT NULL COMMENT 'event_type:out_trade_no:resource_id',
    event_type      VARCHAR(64)  NOT NULL,
    out_trade_no    VARCHAR(32)  NULL,
    transaction_id  VARCHAR(64)  NULL,
    signature       VARCHAR(512) NULL,
    raw_body_cipher VARBINARY(8192) NULL COMMENT '原始报文密文（落库前二次加密）',
    decrypted_body  MEDIUMTEXT   NULL COMMENT '解密后报文（敏感字段脱敏）',
    signature_valid TINYINT(1)   NOT NULL DEFAULT 0,
    process_result  VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/SUCCESS/FAIL/DUPLICATE',
    retry_count     INT          NOT NULL DEFAULT 0,
    cost_millis     BIGINT       NOT NULL DEFAULT 0,
    received_at     DATETIME(3)  NOT NULL,
    processed_at    DATETIME(3)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_notify_dedup (dedup_key),
    KEY idx_notify_pending (process_result, received_at),
    KEY idx_notify_merchant (merchant_id, received_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='回调全留痕（幂等 + 验签结果 + 耗时）';

-- ---------------------------------------------------------------------------
-- 4. 对账（企划书 13.2 / 13.3）
-- ---------------------------------------------------------------------------

CREATE TABLE reconcile_batch (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id         VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id       BIGINT       NOT NULL,
    bill_type         VARCHAR(16)  NOT NULL COMMENT 'TRADE / REFUND / FUND',
    bill_date         DATE         NOT NULL COMMENT '账单日期（T-1）',
    file_hash         CHAR(64)     NULL COMMENT '账单原文件 SHA256',
    total_count       BIGINT       NOT NULL DEFAULT 0 COMMENT '账单汇总笔数',
    total_amount      BIGINT       NOT NULL DEFAULT 0 COMMENT '账单汇总金额（分）',
    status            VARCHAR(16)  NOT NULL COMMENT 'RUNNING/SUCCESS/FAILED/CLOSED',
    failure_reason    VARCHAR(255) NULL,
    created_at        DATETIME(3)  NOT NULL,
    finished_at       DATETIME(3)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_batch_dim (merchant_id, bill_type, bill_date),
    KEY idx_batch_date (bill_date, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='对账批次';

CREATE TABLE reconcile_bill_file (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    batch_id      BIGINT       NOT NULL,
    file_name     VARCHAR(255) NOT NULL,
    storage_path  VARCHAR(512) NOT NULL,
    sha256        CHAR(64)     NOT NULL,
    size_bytes    BIGINT       NOT NULL,
    content_type  VARCHAR(64)  NOT NULL,
    created_at    DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_bill_file_batch (batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='账单原文件留存（事后复核）';

CREATE TABLE reconcile_staging (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    batch_id        BIGINT       NOT NULL,
    line_no         INT          NOT NULL COMMENT '原文件行号',
    out_trade_no    VARCHAR(64)  NULL,
    out_refund_no   VARCHAR(64)  NULL,
    transaction_id  VARCHAR(64)  NULL,
    amount          BIGINT       NOT NULL DEFAULT 0,
    refund_amount   BIGINT       NOT NULL DEFAULT 0,
    fee_amount      BIGINT       NOT NULL DEFAULT 0,
    trade_state     VARCHAR(32)  NULL,
    trade_time      VARCHAR(32)  NULL,
    PRIMARY KEY (id),
    KEY idx_staging_trade (batch_id, out_trade_no),
    KEY idx_staging_refund (batch_id, out_refund_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='账单解析暂存（不做业务判断）';

CREATE TABLE reconcile_detail (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    batch_id          BIGINT       NOT NULL,
    diff_code         VARCHAR(8)   NOT NULL COMMENT 'D01~D07',
    out_trade_no      VARCHAR(64)  NULL,
    out_refund_no     VARCHAR(64)  NULL,
    channel_txn_id    VARCHAR(64)  NULL,
    local_amount      BIGINT       NOT NULL DEFAULT 0,
    channel_amount    BIGINT       NOT NULL DEFAULT 0,
    amount_gap        BIGINT       NOT NULL DEFAULT 0,
    detail            VARCHAR(512) NULL,
    status            VARCHAR(16)  NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN/HANDLED/IGNORED',
    asset_loss_risk   TINYINT(1)   NOT NULL DEFAULT 0,
    handling_action   VARCHAR(32)  NULL,
    handled_by        VARCHAR(64)  NULL,
    handled_note      VARCHAR(512) NULL,
    attachment_path   VARCHAR(512) NULL,
    handled_at        DATETIME(3)  NULL,
    created_at        DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_diff_batch_code (batch_id, diff_code),
    KEY idx_diff_status (status, asset_loss_risk)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='对账差异明细与处理留痕';

-- ---------------------------------------------------------------------------
-- 5. 审计（哈希链，企划书 13.5）
-- ---------------------------------------------------------------------------

CREATE TABLE audit_log (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    trace_id      CHAR(32)     NOT NULL,
    actor_type    VARCHAR(16)  NOT NULL COMMENT 'USER / SYSTEM / API',
    actor_id      VARCHAR(64)  NOT NULL,
    action        VARCHAR(64)  NOT NULL,
    resource_type VARCHAR(32)  NOT NULL,
    resource_id   VARCHAR(64)  NULL,
    before_json   JSON         NULL,
    after_json    JSON         NULL,
    ip            VARCHAR(45)  NULL,
    user_agent    VARCHAR(255) NULL,
    result        VARCHAR(16)  NOT NULL COMMENT 'SUCCESS / FAIL / DENIED',
    created_at    DATETIME(3)  NOT NULL,
    prev_hash     CHAR(64)     NULL,
    hash          CHAR(64)     NOT NULL,
    PRIMARY KEY (id),
    KEY idx_actor_time (actor_id, created_at),
    KEY idx_resource (resource_type, resource_id),
    KEY idx_audit_time (created_at),
    KEY idx_audit_hash (hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='审计日志（哈希链，应用账号仅 INSERT/SELECT）';

-- ---------------------------------------------------------------------------
-- 6. 报表（预聚合，看板禁止实时聚合业务表）
-- ---------------------------------------------------------------------------

CREATE TABLE report_daily (
    id                    BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id             VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id           BIGINT       NOT NULL,
    store_id              BIGINT       NULL COMMENT 'NULL 表示商户维度汇总行',
    stat_date             DATE         NOT NULL,
    transaction_amount    BIGINT       NOT NULL DEFAULT 0,
    refund_amount         BIGINT       NOT NULL DEFAULT 0,
    fee_amount            BIGINT       NOT NULL DEFAULT 0,
    net_received_amount   BIGINT       NOT NULL DEFAULT 0,
    net_settlement_amount BIGINT       NOT NULL DEFAULT 0,
    order_count           BIGINT       NOT NULL DEFAULT 0,
    refund_count          BIGINT       NOT NULL DEFAULT 0,
    created_at            DATETIME(3)  NOT NULL,
    updated_at            DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_report_dim (merchant_id, store_id, stat_date),
    KEY idx_report_date (stat_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='日报预聚合（报表口径唯一实现）';

-- ---------------------------------------------------------------------------
-- 7. 权限与身份
-- ---------------------------------------------------------------------------

CREATE TABLE sys_user (
    id                   BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id            VARCHAR(32)  NOT NULL DEFAULT '0',
    username             VARCHAR(64)  NOT NULL,
    display_name         VARCHAR(64)  NOT NULL,
    password_hash        VARCHAR(255) NOT NULL COMMENT 'Argon2id / bcrypt',
    status               VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    mfa_enabled          TINYINT(1)   NOT NULL DEFAULT 0,
    mfa_secret_cipher    TEXT         NULL COMMENT 'TOTP 密钥密文（信封加密）',
    mfa_wrapped_dek      TEXT         NULL,
    kek_id               VARCHAR(64)  NULL,
    key_version          INT          NOT NULL DEFAULT 0,
    must_change_password TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '首启强制改密',
    failed_attempts      INT          NOT NULL DEFAULT 0,
    locked_until         DATETIME(3)  NULL,
    last_login_at        DATETIME(3)  NULL,
    last_login_ip        VARCHAR(45)  NULL,
    created_at           DATETIME(3)  NOT NULL,
    updated_at           DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='后台用户';

CREATE TABLE sys_role (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    role_code       VARCHAR(64)  NOT NULL,
    role_name       VARCHAR(64)  NOT NULL,
    description     VARCHAR(255) NULL,
    data_scope_type VARCHAR(16)  NOT NULL DEFAULT 'MERCHANT' COMMENT 'ALL / MERCHANT / STORE',
    created_at      DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_role_code (role_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='角色';

CREATE TABLE sys_permission (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    permission_code VARCHAR(64)  NOT NULL COMMENT '如 order:read',
    label           VARCHAR(64)  NOT NULL,
    module          VARCHAR(32)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_permission_code (permission_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='权限点';

CREATE TABLE sys_role_permission (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    role_id         BIGINT       NOT NULL,
    permission_code VARCHAR(64)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_role_permission (role_id, permission_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='角色-权限';

CREATE TABLE sys_user_role (
    id      BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_role (user_id, role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户-角色';

CREATE TABLE sys_data_scope (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    role_id     BIGINT       NOT NULL,
    scope_type  VARCHAR(16)  NOT NULL COMMENT 'MERCHANT / STORE',
    merchant_id BIGINT       NULL,
    store_id    BIGINT       NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_data_scope (role_id, scope_type, merchant_id, store_id),
    KEY idx_scope_role (role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='角色数据范围（商户/门店）';

CREATE TABLE refresh_token (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    user_id       BIGINT       NOT NULL,
    token_hash    CHAR(64)     NOT NULL COMMENT 'SHA-256(明文令牌)，明文从不入库',
    family_id     CHAR(32)     NOT NULL COMMENT '会话家族（轮换链）',
    ip            VARCHAR(45)  NULL,
    user_agent    VARCHAR(255) NULL,
    issued_at     DATETIME(3)  NOT NULL,
    expires_at    DATETIME(3)  NOT NULL,
    used_at       DATETIME(3)  NULL,
    revoked       TINYINT(1)   NOT NULL DEFAULT 0,
    revoke_reason VARCHAR(64)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_token_hash (token_hash),
    KEY idx_token_user (user_id),
    KEY idx_token_family (family_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='刷新令牌（一次性使用 + 轮换 + 重放即撤销全家族）';

-- ---------------------------------------------------------------------------
-- 8. 小程序用户与幂等记录
-- ---------------------------------------------------------------------------

CREATE TABLE mp_user (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id   VARCHAR(32)  NOT NULL DEFAULT '0',
    appid       VARCHAR(32)  NOT NULL,
    openid      VARCHAR(64)  NOT NULL,
    unionid     VARCHAR(64)  NULL COMMENT '跨应用识别（绑定同一开放平台时存在）',
    business_id VARCHAR(64)  NULL COMMENT '在本后台内的业务身份',
    merchant_id BIGINT       NULL,
    store_id    BIGINT       NULL,
    created_at  DATETIME(3)  NOT NULL,
    updated_at  DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_appid_openid (appid, openid),
    KEY idx_mp_unionid (unionid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='小程序用户（openid 是 per-appid 的）';

CREATE TABLE idempotency_record (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    idem_key        VARCHAR(128) NOT NULL,
    fingerprint     CHAR(64)     NOT NULL COMMENT 'method+path+SHA256(body)',
    status          VARCHAR(16)  NOT NULL COMMENT 'PENDING / DONE',
    response_status INT          NULL,
    response_body   MEDIUMTEXT   NULL,
    expires_at      DATETIME(3)  NOT NULL,
    created_at      DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_idem_key (idem_key),
    KEY idx_idem_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='写接口幂等记录（24h）';

-- ---------------------------------------------------------------------------
-- 9. P1 预留：分账接收方与风控（仅建表，MVP 不启用）
-- ---------------------------------------------------------------------------

CREATE TABLE profit_sharing_receiver (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    tenant_id    VARCHAR(32)  NOT NULL DEFAULT '0',
    merchant_id  BIGINT       NOT NULL,
    receiver_type VARCHAR(16) NOT NULL COMMENT 'MERCHANT / PERSONAL_OPENID',
    account      VARCHAR(64)  NOT NULL,
    name         VARCHAR(128) NULL,
    ratio_bp     INT          NOT NULL DEFAULT 0,
    status       VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_at   DATETIME(3)  NOT NULL,
    updated_at   DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_receiver (merchant_id, account)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分账接收方（P1）';

CREATE TABLE risk_rule (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    rule_code   VARCHAR(64)  NOT NULL,
    rule_name   VARCHAR(128) NOT NULL,
    expression  VARCHAR(512) NOT NULL,
    action      VARCHAR(16)  NOT NULL COMMENT 'BLOCK / REVIEW / ALERT',
    enabled     TINYINT(1)   NOT NULL DEFAULT 1,
    created_at  DATETIME(3)  NOT NULL,
    updated_at  DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_risk_rule (rule_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风控规则（P1）';

CREATE TABLE risk_hit (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    rule_code     VARCHAR(64)  NOT NULL,
    resource_type VARCHAR(32)  NOT NULL,
    resource_id   VARCHAR(64)  NOT NULL,
    action_taken  VARCHAR(16)  NOT NULL,
    detail        VARCHAR(512) NULL,
    created_at    DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_risk_hit_resource (resource_type, resource_id),
    KEY idx_risk_hit_time (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风控命中记录（P1）';
