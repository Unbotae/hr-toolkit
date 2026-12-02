package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.platform.config.PrivateStore;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.KeyPair;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

final class BackupSshKeyVault {
    private BackupSshKeyVault() {}

    static void save(Path file, KeyPair key) throws Exception {
        byte[] encoded;
        try (KeyBuffer buffer = new KeyBuffer()) {
            key.writePrivateKey(buffer);
            encoded = buffer.toByteArray();
        }
        try {
            new PrivateStore(file).transact(records -> {
                if (records.containsKey("ssh-private")) throw new IOException("SSH 密钥已存在");
                records.put("ssh-private", encoded);
                return null;
            });
        } finally { Arrays.fill(encoded, (byte) 0); }
    }

    private static byte[] read(Path file) throws IOException {
        return new PrivateStore(file).transact(records -> {
            byte[] key = records.get("ssh-private");
            if (key == null) throw new IOException("SSH 密钥缺失");
            return key;
        });
    }

    static KeyPair load(Path file, JSch ssh) throws Exception {
        byte[] key = read(file);
        try { return KeyPair.load(ssh, key, null); }
        finally { Arrays.fill(key, (byte) 0); }
    }

    static void addIdentity(Path file, JSch ssh) throws Exception {
        byte[] key = read(file);
        try { ssh.addIdentity(file.getFileName().toString(), key, null, null); }
        finally { Arrays.fill(key, (byte) 0); }
    }

    private static final class KeyBuffer extends ByteArrayOutputStream {
        @Override public void close() { Arrays.fill(buf, (byte) 0); }
    }
}
