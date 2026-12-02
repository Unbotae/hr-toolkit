package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.config.PrivateStore;
import java.io.*;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import javax.net.ssl.*;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

final class SiteBrowserTls {
    private SiteBrowserTls() {}

    static SSLContext open(PrivateStore store, String displayHost) throws Exception {
        byte[] bundle = store.transact(records -> {
            byte[] saved = records.get("browser-tls");
            if (saved != null) return saved;
            try {
                byte[] created = generate(displayHost);
                records.put("browser-tls", created);
                return created;
            } catch (Exception failure) { throw new IOException("生成主控 HTTPS 证书失败", failure); }
        });
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(new ByteArrayInputStream(bundle), new char[0]);
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, new char[0]);
        SSLContext context = SSLContext.getInstance("TLSv1.2");
        context.init(factory.getKeyManagers(), null, null);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("browser").getEncoded());
        StringBuilder fingerprint = new StringBuilder();
        for (byte x : hash) fingerprint.append(String.format("%02X", x & 255));
        System.out.println("主控 HTTPS 证书 SHA-256 " + fingerprint);
        return context;
    }

    private static byte[] generate(String displayHost) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072);
        KeyPair pair = generator.generateKeyPair();
        Instant now = Instant.now();
        X500Name subject = new X500Name("CN=HR Toolkit Console");
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject, new BigInteger(150,new SecureRandom()).add(BigInteger.ONE),
                Date.from(now.minusSeconds(300)),Date.from(now.plusSeconds(365L*86400)),subject,pair.getPublic());
        Set<String> ips = new LinkedHashSet<>();
        for (NetworkInterface iface : Collections.list(NetworkInterface.getNetworkInterfaces()))
            for (InetAddress address : Collections.list(iface.getInetAddresses())) ips.add(address.getHostAddress().split("%")[0]);
        List<GeneralName> names = new ArrayList<>();
        names.add(new GeneralName(GeneralName.dNSName,"localhost"));
        for (String ip : ips) names.add(new GeneralName(GeneralName.iPAddress,ip));
        if (displayHost != null && displayHost.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,251}") && !displayHost.matches("[0-9.]+"))
            names.add(new GeneralName(GeneralName.dNSName,displayHost));
        builder.addExtension(Extension.subjectAlternativeName,false,new GeneralNames(names.toArray(new GeneralName[0])));
        X509Certificate cert = new JcaX509CertificateConverter().getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate())));
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null,new char[0]); keys.setKeyEntry("browser",pair.getPrivate(),new char[0],new Certificate[]{cert});
        ByteArrayOutputStream encoded = new ByteArrayOutputStream(); keys.store(encoded,new char[0]); return encoded.toByteArray();
    }
}
