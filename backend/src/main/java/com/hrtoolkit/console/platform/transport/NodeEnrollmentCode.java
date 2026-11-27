package com.hrtoolkit.console.platform.transport;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;

final class NodeEnrollmentCode {
    static final int FINGERPRINT_LENGTH = 32;
    static final int SECRET_LENGTH = 24;
    private static final byte VERSION = 2;
    private static final int DECODED_LENGTH = 1 + FINGERPRINT_LENGTH + SECRET_LENGTH;

    private final byte[] fingerprint;
    private final byte[] secret;

    private NodeEnrollmentCode(byte[] fingerprint, byte[] secret) {
        this.fingerprint = fingerprint;
        this.secret = secret;
    }

    static String encode(byte[] fingerprint, byte[] secret) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(DECODED_LENGTH)
                .put(VERSION).put(fingerprint).put(secret).array());
    }

    static NodeEnrollmentCode parse(String code) {
        if (code == null || code.length() != 76 || !code.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("登记码格式不正确");
        }
        byte[] data = Base64.getUrlDecoder().decode(code);
        if (data.length != DECODED_LENGTH || data[0] != VERSION) {
            throw new IllegalArgumentException("登记码版本不正确");
        }
        return new NodeEnrollmentCode(Arrays.copyOfRange(data, 1, 1 + FINGERPRINT_LENGTH),
                Arrays.copyOfRange(data, 1 + FINGERPRINT_LENGTH, data.length));
    }

    byte[] fingerprint() { return fingerprint; }
    byte[] secret() { return secret; }
}
