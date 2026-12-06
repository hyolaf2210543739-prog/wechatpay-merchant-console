package io.github.wxmc.application.dto;

/**
 * 令牌对（访问令牌 + 刷新令牌）。
 */
public record TokenPair(String accessToken, String refreshToken, long expiresInSeconds) {
}
