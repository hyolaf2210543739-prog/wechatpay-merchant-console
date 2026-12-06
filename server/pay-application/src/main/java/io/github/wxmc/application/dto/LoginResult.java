package io.github.wxmc.application.dto;

/**
 * 登录结果。
 *
 * <p>管理员/财务强制 MFA（企划书 11.2）：密码通过但尚未二次验证时，
 * 只返回 {@code requiresMfa=true} 与一次性挑战令牌，绝不返回访问令牌。</p>
 */
public record LoginResult(
    boolean requiresMfa,
    String challengeToken,
    String accessToken,
    String refreshToken,
    long expiresInSeconds,
    boolean mustChangePassword
) {

    public static LoginResult mfaChallenge(String challengeToken, boolean mustChangePassword) {
        return new LoginResult(true, challengeToken, null, null, 0, mustChangePassword);
    }

    public static LoginResult tokens(String accessToken, String refreshToken, long expiresInSeconds,
                                     boolean mustChangePassword) {
        return new LoginResult(false, null, accessToken, refreshToken, expiresInSeconds, mustChangePassword);
    }
}
