package com.hrtoolkit.console.features.initialization;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SecretHasherTest {
    @Test
    void usesUniqueSaltAndVerifiesWithoutStoringTheSecret() {
        SecretHasher hasher = new SecretHasher();
        SecretHasher.HashedSecret first = hasher.hash("secondary-secret");
        SecretHasher.HashedSecret second = hasher.hash("secondary-secret");

        assertThat(first.getSalt()).isNotEqualTo(second.getSalt());
        assertThat(first.getHash()).isNotEqualTo("secondary-secret");
        assertThat(hasher.matches("secondary-secret", first.getSalt(), first.getHash(), first.getIterations())).isTrue();
        assertThat(hasher.matches("wrong", first.getSalt(), first.getHash(), first.getIterations())).isFalse();
    }
}
