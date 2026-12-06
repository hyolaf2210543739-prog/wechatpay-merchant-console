package io.github.wxmc.adapter.web.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.application.port.TokenIssuer;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class JwtTokenIssuerTest {

    private static final String SECRET = "unit-test-secret-0123456789-abcdefghijklmn";
    private static final Set<Permission> PERMISSIONS = Set.of(Permission.ORDER_READ, Permission.REFUND_CREATE);

    private JwtTokenIssuer issuer(Duration ttl) {
        return new JwtTokenIssuer(SECRET, ttl, Duration.ofMinutes(5));
    }

    @Test
    @DisplayName("签发并解析：主体、角色、权限点、数据范围、MFA 状态全部还原")
    void roundTrip() {
        JwtTokenIssuer issuer = issuer(Duration.ofMinutes(15));
        DataScope scope = DataScope.ofMerchants(Set.of(1L, 2L));
        TokenIssuer.IssuedAccessToken issued = issuer.issueAccessToken(7L, "alice",
            Set.of("FINANCE"), PERMISSIONS, scope, true);

        TokenIssuer.AccessClaims claims = issuer.parse(issued.token()).orElseThrow();
        assertThat(claims.userId()).isEqualTo(7L);
        assertThat(claims.username()).isEqualTo("alice");
        assertThat(claims.roles()).containsExactly("FINANCE");
        assertThat(claims.permissions()).containsExactlyInAnyOrder(Permission.ORDER_READ,
            Permission.REFUND_CREATE);
        assertThat(claims.scope().type()).isEqualTo(io.github.wxmc.domain.rbac.DataScopeType.MERCHANT);
        assertThat(claims.scope().merchantIds()).containsExactlyInAnyOrder(1L, 2L);
        assertThat(claims.mfaBound()).isTrue();
        assertThat(issued.jti()).hasSize(32);
    }

    @Test
    @DisplayName("数据范围语义：ALL 与 none 不会在令牌里被混淆")
    void dataScopeSemantics() {
        JwtTokenIssuer issuer = issuer(Duration.ofMinutes(15));
        var all = issuer.parse(issuer.issueAccessToken(1L, "a", Set.of(), Set.of(), DataScope.all(), false)
            .token()).orElseThrow();
        assertThat(all.scope().allowsMerchant(999L)).isTrue();

        var none = issuer.parse(issuer.issueAccessToken(1L, "a", Set.of(), Set.of(), DataScope.none(), false)
            .token()).orElseThrow();
        assertThat(none.scope().allowsMerchant(999L)).isFalse();
    }

    @Test
    @DisplayName("篡改令牌即失效（签名校验）")
    void tamperedTokenRejected() {
        JwtTokenIssuer issuer = issuer(Duration.ofMinutes(15));
        String token = issuer.issueAccessToken(1L, "a", Set.of(), Set.of(), DataScope.all(), false).token();
        String tampered = token.substring(0, token.length() - 3) + "abc";
        assertThat(issuer.parse(tampered)).isEmpty();
        assertThat(issuer.parse("not-a-token")).isEmpty();
    }

    @Test
    @DisplayName("过期令牌失效")
    void expiredTokenRejected() {
        JwtTokenIssuer issuer = issuer(Duration.ofSeconds(-1));
        String token = issuer.issueAccessToken(1L, "a", Set.of(), Set.of(), DataScope.all(), false).token();
        assertThat(issuer.parse(token)).isEmpty();
    }

    @Test
    @DisplayName("MFA 挑战令牌不能当访问令牌使用（typ 隔离）")
    void challengeTokenIsolation() {
        JwtTokenIssuer issuer = issuer(Duration.ofMinutes(15));
        String challenge = issuer.issueMfaChallenge(9L, "bob", Instant.now().plus(Duration.ofMinutes(5)));
        assertThat(issuer.parse(challenge)).isEmpty();
        assertThat(issuer.parseMfaChallenge(challenge).orElseThrow().userId()).isEqualTo(9L);

        String access = issuer.issueAccessToken(9L, "bob", Set.of(), Set.of(), DataScope.all(), false).token();
        assertThat(issuer.parseMfaChallenge(access)).isEmpty();
    }

    @Test
    @DisplayName("密钥过短立即失败：绝不带着弱密钥启动")
    void weakSecretRejected() {
        assertThatThrownBy(() -> new JwtTokenIssuer("short", Duration.ofMinutes(15), Duration.ofMinutes(5)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("WXMC_JWT_SECRET");
        assertThatThrownBy(() -> new JwtTokenIssuer(null, Duration.ofMinutes(15), Duration.ofMinutes(5)))
            .isInstanceOf(IllegalStateException.class);
    }
}
