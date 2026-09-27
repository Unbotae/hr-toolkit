package com.hrtoolkit.console.features.initialization;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

public final class SecretHasher {
    private static final int ITERATIONS = 120000;
    private static final int KEY_BITS = 256;
    private final SecureRandom random = new SecureRandom();

    public HashedSecret hash(String secret) {
        if (secret == null) {
            throw new IllegalArgumentException("密钥内容不能为空");
        }
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        return new HashedSecret(Base64.getEncoder().encodeToString(salt),
                Base64.getEncoder().encodeToString(derive(secret, salt, ITERATIONS)), ITERATIONS);
    }

    public boolean matches(String secret, String salt, String expectedHash, int iterations) {
        if (secret == null || salt == null || expectedHash == null || iterations <= 0) {
            return false;
        }
        try {
            byte[] actual = derive(secret, Base64.getDecoder().decode(salt), iterations);
            return MessageDigest.isEqual(actual, Base64.getDecoder().decode(expectedHash));
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static byte[] derive(String secret, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(secret.toCharArray(), salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception exception) {
            throw new IllegalStateException("当前 Java 环境不支持二级密码安全存储", exception);
        } finally {
            spec.clearPassword();
        }
    }

    public static final class HashedSecret {
        private final String salt;
        private final String hash;
        private final int iterations;

        private HashedSecret(String salt, String hash, int iterations) {
            this.salt = salt;
            this.hash = hash;
            this.iterations = iterations;
        }

        public String getSalt() { return salt; }
        public String getHash() { return hash; }
        public int getIterations() { return iterations; }
    }
}
