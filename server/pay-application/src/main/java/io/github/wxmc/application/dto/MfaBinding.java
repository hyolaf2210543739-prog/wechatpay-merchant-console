package io.github.wxmc.application.dto;

/**
 * MFA 绑定信息：密钥 + 二维码 URI（前端渲染成二维码，用户用验证器扫码）。
 */
public record MfaBinding(String secretBase32, String otpauthUri) {
}
