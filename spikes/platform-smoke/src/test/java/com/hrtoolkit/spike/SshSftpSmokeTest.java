package com.hrtoolkit.spike;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.KeyPair;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Properties;
import java.util.Vector;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

public final class SshSftpSmokeTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 3 && "generate".equals(args[0])) {
            generateKey(Paths.get(args[1]), Paths.get(args[2]));
            System.out.println("PASS SshSftpSmokeTest key-generation");
            return;
        }
        if (args.length == 0) {
            System.out.println("SKIP SshSftpSmokeTest requires a configured SSH target");
            return;
        }
        if (args.length != 5) {
            throw new IllegalArgumentException("Expected host port user privateKey remoteDirectory");
        }
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String user = args[2];
        Path privateKey = Paths.get(args[3]);
        String remoteDirectory = args[4];
        verifyPinnedSftp(host, port, user, privateKey, remoteDirectory);
        System.out.println("PASS SshSftpSmokeTest host=" + host + " port=" + port + " user=" + user);
    }

    private static void generateKey(Path privateKey, Path publicKey) throws Exception {
        JSch jsch = new JSch();
        KeyPair pair = KeyPair.genKeyPair(jsch, KeyPair.RSA, 3072);
        try {
            pair.writePrivateKey(privateKey.toString());
            pair.writePublicKey(publicKey.toString(), "hr-toolkit-validation");
        } finally {
            pair.dispose();
        }
    }

    private static void verifyPinnedSftp(
            String host, int port, String user, Path privateKey, String remoteDirectory)
            throws Exception {
        JSch jsch = new JSch();
        jsch.addIdentity(privateKey.toString());

        Session enrollment = connect(jsch, host, port, user, "no");
        HostKey observed = enrollment.getHostKey();
        byte[] keyBytes = Base64.getDecoder().decode(observed.getKey());
        enrollment.disconnect();
        jsch.getHostKeyRepository().add(
                new HostKey(host, keyBytes), null);

        Session session = connect(jsch, host, port, user, "yes");
        ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
        sftp.connect(10000);
        Path localDirectory = Files.createTempDirectory("hr-toolkit-sftp-");
        Path upload = localDirectory.resolve("upload.bin");
        Path download = localDirectory.resolve("download.bin");
        String partial = remoteDirectory + "/payload.bin.part";
        String completed = remoteDirectory + "/payload.bin";
        String renamed = remoteDirectory + "/payload-renamed.bin";
        String failed = remoteDirectory + "/failed.bin.part";
        try {
            long expectedCrc = writePayload(upload, 32L * 1024L * 1024L);
            sftp.put(upload.toString(), partial);
            sftp.rename(partial, completed);
            if (sftp.lstat(completed).getSize() != Files.size(upload)) {
                throw new AssertionError("SFTP uploaded size mismatch");
            }
            sftp.rename(completed, renamed);
            sftp.get(renamed, download.toString());
            if (checksum(download) != expectedCrc) {
                throw new AssertionError("SFTP downloaded CRC mismatch");
            }

            Vector<?> listing = sftp.ls(remoteDirectory);
            boolean found = false;
            for (Object entry : listing) {
                if (entry.toString().contains("payload-renamed.bin")) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw new AssertionError("SFTP listing missed uploaded file");
            }

            verifyCancelledUploadCleanup(jsch, host, port, user, failed, sftp);
        } finally {
            removeIfPresent(sftp, partial);
            removeIfPresent(sftp, completed);
            removeIfPresent(sftp, renamed);
            sftp.disconnect();
            session.disconnect();
            Files.deleteIfExists(download);
            Files.deleteIfExists(upload);
            Files.deleteIfExists(localDirectory);
        }
    }

    private static Session connect(
            JSch jsch, String host, int port, String user, String strictHostKeyChecking)
            throws Exception {
        Session session = jsch.getSession(user, host, port);
        Properties config = new Properties();
        config.setProperty("StrictHostKeyChecking", strictHostKeyChecking);
        config.setProperty("PreferredAuthentications", "publickey");
        session.setConfig(config);
        session.connect(10000);
        return session;
    }

    private static void verifyCancelledUploadCleanup(
            JSch jsch,
            String host,
            int port,
            String user,
            final String failed,
            ChannelSftp cleanupChannel) throws Exception {
        final Session failureSession = connect(jsch, host, port, user, "yes");
        final ChannelSftp failureChannel = (ChannelSftp) failureSession.openChannel("sftp");
        failureChannel.connect(10000);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread upload = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    failureChannel.put(new SlowInputStream(64L * 1024L * 1024L), failed);
                } catch (Throwable error) {
                    failure.set(error);
                }
            }
        }, "sftp-cancelled-upload");
        upload.start();
        Thread.sleep(250L);
        failureChannel.disconnect();
        failureSession.disconnect();
        upload.join(5000L);
        if (upload.isAlive()) {
            throw new AssertionError("SFTP upload thread survived channel cancellation");
        }
        removeIfPresent(cleanupChannel, failed);
        if (failure.get() == null || exists(cleanupChannel, failed)) {
            throw new AssertionError("Cancelled SFTP upload did not fail and clean its partial file");
        }
    }

    private static long writePayload(Path file, long size) throws Exception {
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[64 * 1024];
        long written = 0L;
        try (OutputStream output = Files.newOutputStream(file)) {
            while (written < size) {
                int count = (int) Math.min(buffer.length, size - written);
                for (int index = 0; index < count; index++) {
                    buffer[index] = (byte) ((written + index) * 17L + 3L);
                }
                output.write(buffer, 0, count);
                crc.update(buffer, 0, count);
                written += count;
            }
        }
        return crc.getValue();
    }

    private static long checksum(Path file) throws Exception {
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = Files.newInputStream(file)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                crc.update(buffer, 0, read);
            }
        }
        return crc.getValue();
    }

    private static boolean exists(ChannelSftp sftp, String path) throws Exception {
        try {
            sftp.lstat(path);
            return true;
        } catch (SftpException error) {
            if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                return false;
            }
            throw error;
        }
    }

    private static void removeIfPresent(ChannelSftp sftp, String path) throws Exception {
        if (exists(sftp, path)) {
            sftp.rm(path);
        }
    }

    private static final class SlowInputStream extends InputStream {
        private long remaining;

        private SlowInputStream(long size) {
            remaining = size;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0L) {
                return -1;
            }
            remaining--;
            return 0x5a;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0L) {
                return -1;
            }
            int count = (int) Math.min(Math.min(length, 32 * 1024), remaining);
            for (int index = 0; index < count; index++) {
                buffer[offset + index] = 0x5a;
            }
            remaining -= count;
            try {
                Thread.sleep(5L);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", error);
            }
            return count;
        }
    }
}
