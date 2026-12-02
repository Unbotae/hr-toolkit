package com.hrtoolkit.console.bootstrap;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.util.Arrays;
import java.util.Enumeration;

final class CenterBrowserTls {
    private CenterBrowserTls() {
    }

    static SSLContext load(Path keystore, Path passwordFile) throws IOException, GeneralSecurityException {
        char[] password = readPassword(passwordFile);
        try (InputStream input = Files.newInputStream(keystore)) {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(input, password);
            boolean hasKey = false;
            for (Enumeration<String> aliases = store.aliases(); aliases.hasMoreElements();) {
                String alias = aliases.nextElement();
                if (store.isKeyEntry(alias) && store.getKey(alias, password) instanceof PrivateKey
                        && store.getCertificate(alias) != null) {
                    hasKey = true;
                    break;
                }
            }
            if (!hasKey) throw new GeneralSecurityException("主控 HTTPS 证书库需要服务器证书和私钥");
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);
            return context;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private static char[] readPassword(Path file) throws IOException {
        int maxPasswordLength = 1024;
        char[] buffer = new char[maxPasswordLength + 3];
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int end = 0;
            int count;
            while (end < buffer.length && (count = reader.read(buffer, end, buffer.length - end)) != -1) {
                end += count;
            }
            if (end > 0 && buffer[end - 1] == '\n') {
                end--;
                if (end > 0 && buffer[end - 1] == '\r') end--;
            }
            if (end == 0 || end > maxPasswordLength) throw new IOException("主控 HTTPS 证书密码文件为空或过长");
            for (int i = 0; i < end; i++) {
                if (buffer[i] == '\n' || buffer[i] == '\r') {
                    throw new IOException("主控 HTTPS 证书密码文件只能包含一行密码");
                }
            }
            return Arrays.copyOf(buffer, end);
        } finally {
            Arrays.fill(buffer, '\0');
        }
    }
}
