package com.hrtoolkit.console.features.database.backup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;
class BackupSshKeyVaultTest {
    @TempDir Path work;
    @Test void privateKeyIsReadByJschFromMemoryAndNeverWrittenAsPem() throws Exception {
        com.jcraft.jsch.JSch ssh=new com.jcraft.jsch.JSch();
        com.jcraft.jsch.KeyPair generated=com.jcraft.jsch.KeyPair.genKeyPair(ssh,com.jcraft.jsch.KeyPair.RSA,2048);
        Path file=work.resolve("key.vault");
        BackupSshKeyVault.save(file,generated);
        try {
            assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)).doesNotContain("BEGIN RSA PRIVATE KEY","BEGIN PRIVATE KEY");
            com.jcraft.jsch.KeyPair restored=BackupSshKeyVault.load(file,ssh);
            try {assertThat(restored.getPublicKeyBlob()).isEqualTo(generated.getPublicKeyBlob());}
            finally { restored.dispose(); }
            BackupSshKeyVault.addIdentity(file,ssh);
            assertThat(ssh.getIdentityNames()).isNotEmpty();
        } finally {generated.dispose();ssh.removeAllIdentity();}
    }
}
