-- =============================================================================
-- 商户级密钥（企划书 11.3 密钥分级 L4）
--
-- 为什么要单独加列而不是塞进 merchant_cert：
--   私钥是"证书"的附属物（轮换时换一份），而 APIv3 密钥与 AppSecret 是"商户号"的附属物，
--   生命周期不同。混在一起会导致证书轮换时把 APIv3 密钥一起换掉——那会立刻让所有回调解不开。
--
-- 存储形态与 merchant_cert 一致：AES-256-GCM 密文 + 被 KEK 包裹的 DEK + kek_id/version，
-- 解密只发生在内存，且由 SecretCipher 记账（解密审计 + 独立限流）。
-- =============================================================================

ALTER TABLE merchant
    ADD COLUMN api_v3_key_cipher      MEDIUMTEXT   NULL COMMENT 'APIv3 密钥密文（32 字节明文经 AES-256-GCM）' AFTER contact_phone_cipher,
    ADD COLUMN api_v3_key_wrapped_dek TEXT         NULL COMMENT '被 KEK 包裹的 DEK',
    ADD COLUMN api_v3_key_kek_id      VARCHAR(64)  NULL COMMENT 'KEK 标识（支持多版本并存）',
    ADD COLUMN api_v3_key_version     INT          NULL COMMENT '密钥版本',
    ADD COLUMN app_secret_cipher      MEDIUMTEXT   NULL COMMENT '小程序 AppSecret 密文' AFTER api_v3_key_version,
    ADD COLUMN app_secret_wrapped_dek TEXT         NULL COMMENT '被 KEK 包裹的 DEK',
    ADD COLUMN app_secret_kek_id      VARCHAR(64)  NULL,
    ADD COLUMN app_secret_version     INT          NULL;
