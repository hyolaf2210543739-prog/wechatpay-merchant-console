package io.github.wxmc.adapter.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PasswordHasherTest {

    private final PasswordHashers hasher = new PasswordHashers();

    @Test
    @DisplayName("Argon2id：同一口令两次哈希不同（随机盐），但都能校验通过")
    void argon2RoundTrip() {
        String first = hasher.hash("Correct#Horse9Battery");
        String second = hasher.hash("Correct#Horse9Battery");
        assertThat(first).startsWith("$argon2id$v=19$m=65536,t=3,p=4$");
        assertThat(first).isNotEqualTo(second);
        assertThat(hasher.verify("Correct#Horse9Battery", first)).isTrue();
        assertThat(hasher.verify("Correct#Horse9Battery", second)).isTrue();
        assertThat(hasher.verify("wrong-password", first)).isFalse();
    }

    @Test
    @DisplayName("兼容历史 bcrypt 哈希，便于平滑迁移")
    void bcryptCompatibility() {
        String bcrypt = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(10)
            .encode("Legacy#Passw0rd");
        assertThat(hasher.verify("Legacy#Passw0rd", bcrypt)).isTrue();
        assertThat(hasher.verify("nope", bcrypt)).isFalse();
    }

    @Test
    @DisplayName("非法/空哈希一律 false，不抛异常")
    void invalidHashes() {
        assertThat(hasher.verify("x", null)).isFalse();
        assertThat(hasher.verify(null, "abc")).isFalse();
        assertThat(hasher.verify("x", "")).isFalse();
        assertThat(hasher.verify("x", "$argon2id$v=19$m=bad,t=3,p=4$aaaa$bbbb")).isFalse();
        assertThat(hasher.verify("x", "$2b$broken")).isFalse();
    }
}
