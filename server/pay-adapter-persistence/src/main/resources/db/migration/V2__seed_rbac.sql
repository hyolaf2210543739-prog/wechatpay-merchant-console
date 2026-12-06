-- =============================================================================
-- V2 · RBAC 基线数据（企划书 11.2 / 11.6 / 附录 B）
--
-- 为什么种子数据也走 Flyway 而不是"应用启动时检查并插入"：
--   1. 权限点是接口契约的一部分，必须与代码版本一起被评审和回滚；
--   2. 启动期写库会引入"多实例同时插入"的竞争，且失败后状态不明；
--   3. 私有化部署要能回答"这个权限码是哪个版本加进来的"——Flyway 的 checksum
--      与版本号就是答案。
--
-- 设计取舍：
--   * 权限码一律等于 domain 层 `Permission` 枚举的 code，避免"两处维护、慢慢漂移"；
--   * 内置角色只给"最小可用集"，尤其财务/运营的 data_scope_type=MERCHANT 且
--     sys_data_scope 里没有行 —— 即"默认一个商户都看不到"，由管理员显式授权。
--     这正是 DataScope 的设计意图（空集合 ≠ ALL，宁可少看不可越权）；
--   * 只有 SUPER_ADMIN 与 AUDITOR 给 ALL：前者要能分配一切，后者是只读审计视角，
--     需要看到全量才能发现异常（AUDITOR 无任何写权限，见下方权限集）。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 1. 权限点（与 io.github.wxmc.domain.rbac.Permission 一一对应）
-- ---------------------------------------------------------------------------

INSERT INTO sys_permission (permission_code, label, module) VALUES
    ('order:read', '订单查看', 'order'),
    ('order:fix', '订单人工处置', 'order'),
    ('refund:create', '发起退款', 'refund'),
    ('refund:approve', '退款复核', 'refund'),
    ('merchant:read', '商户查看', 'merchant'),
    ('merchant:manage', '商户维护', 'merchant'),
    ('cert:manage', '证书管理', 'cert'),
    ('reconcile:read', '对账查看', 'reconcile'),
    ('reconcile:handle', '对账差异处理', 'reconcile'),
    ('report:read', '报表查看', 'report'),
    ('data:export', '数据导出', 'report'),
    ('user:manage', '用户管理', 'system'),
    ('role:manage', '角色与权限管理', 'system'),
    ('audit:read', '审计日志查看', 'audit'),
    ('config:manage', '系统配置', 'system');

-- ---------------------------------------------------------------------------
-- 2. 四个内置角色
-- ---------------------------------------------------------------------------

INSERT INTO sys_role (role_code, role_name, description, data_scope_type, created_at) VALUES
    ('SUPER_ADMIN', '超级管理员', '全部功能权限，数据范围全公司', 'ALL', UTC_TIMESTAMP(3)),
    ('FINANCE', '财务', '退款发起与复核、对账差异处理；数据范围需显式授权', 'MERCHANT', UTC_TIMESTAMP(3)),
    ('OPERATOR', '运营', '订单查看与人工处置；数据范围需显式授权', 'MERCHANT', UTC_TIMESTAMP(3)),
    ('AUDITOR', '审计', '只读：审计日志、对账、报表、导出；数据范围全公司', 'ALL', UTC_TIMESTAMP(3));

-- ---------------------------------------------------------------------------
-- 3. 角色 → 权限
--    用 SELECT + JOIN 而不是写死 role_id，避免依赖自增起始值与插入顺序。
-- ---------------------------------------------------------------------------

-- 超级管理员：全部权限
INSERT INTO sys_role_permission (role_id, permission_code)
SELECT r.id, p.permission_code
FROM sys_role r
CROSS JOIN sys_permission p
WHERE r.role_code = 'SUPER_ADMIN';

-- 财务：能看能退能核，不能改权限、不能动证书
INSERT INTO sys_role_permission (role_id, permission_code)
SELECT r.id, p.permission_code
FROM sys_role r
CROSS JOIN sys_permission p
WHERE r.role_code = 'FINANCE'
  AND p.permission_code IN ('order:read', 'refund:create', 'refund:approve', 'merchant:read',
                            'reconcile:read', 'reconcile:handle', 'report:read', 'data:export', 'audit:read');

-- 运营：日常查单与人工处置，不给退款复核（避免自审）
INSERT INTO sys_role_permission (role_id, permission_code)
SELECT r.id, p.permission_code
FROM sys_role r
CROSS JOIN sys_permission p
WHERE r.role_code = 'OPERATOR'
  AND p.permission_code IN ('order:read', 'order:fix', 'refund:create', 'merchant:read', 'report:read');

-- 审计：全只读，无任何写权限
INSERT INTO sys_role_permission (role_id, permission_code)
SELECT r.id, p.permission_code
FROM sys_role r
CROSS JOIN sys_permission p
WHERE r.role_code = 'AUDITOR'
  AND p.permission_code IN ('order:read', 'merchant:read', 'reconcile:read', 'report:read',
                            'audit:read', 'data:export');
