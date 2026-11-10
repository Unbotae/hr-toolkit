package com.hrtoolkit.console.platform.accounts;

import com.hrtoolkit.console.features.initialization.SecretHasher.HashedSecret;
import java.util.Base64;

/** Persistence-only hash tuple. No public getters, serialization API or plaintext field. */
final class AccountCredential {
    final String salt;
    final String hash;
    final int iterations;

    private AccountCredential(String salt, String hash, int iterations) {
        this.salt = salt;
        this.hash = hash;
        this.iterations = iterations;
    }

    static AccountCredential from(HashedSecret secret) {
        return restore(secret.getSalt(), secret.getHash(), secret.getIterations());
    }

    static AccountCredential restore(String salt, String hash, Integer iterations) {
        if (salt == null && hash == null && iterations == null) return null;
        try {
            // Accept the existing hasher's tuple shape; bound restored work to avoid corrupt costs.
            if (salt == null || hash == null || iterations == null || iterations < 120000 || iterations > 1000000
                    || salt.length() > 64 || hash.length() > 128
                    || Base64.getDecoder().decode(salt).length != 16
                    || Base64.getDecoder().decode(hash).length != 32)
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("Invalid stored credential tuple");
        }
        return new AccountCredential(salt, hash, iterations);
    }
}
