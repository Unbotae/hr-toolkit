package com.hrtoolkit.console.platform.transport;

import com.hrtoolkit.console.platform.config.PrivateStore;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.UUID;
import java.util.zip.ZipOutputStream;
import java.util.zip.ZipEntry;

/** Issues a separate identity and pinned center to each registered system. */
public final class NodeInstaller {
    private static final String[] TEMPLATE_FILES = {"hr-toolkit-console.jar", "deploy/node.sh", "deploy/start.sh", "deploy/stop.sh", "deploy/process-identity.sh"};
    private static final String BUNDLED = "/META-INF/hr-toolkit/node-template/";
    private static final boolean EMBEDDED = NodeInstaller.class.getResource("/META-INF/hr-toolkit-runtime-role") != null;
    private final CenterNodeRegistry registry;
    private final PeerIdentity center;
    private final Path distribution;
    private final Path privateDirectory;
    private final PrivateStore secrets;

    public NodeInstaller(CenterNodeRegistry registry, PeerIdentity center, Path distribution, Path work) {
        this.registry = registry;
        this.center = center;
        this.distribution = distribution;
        this.privateDirectory = work;
        this.secrets = new PrivateStore(work.resolve("issued-nodes.vault"));
    }

    public synchronized CenterNodeRegistry.NodeView issue(String name, String rawAddress) throws IOException {
        if (name == null || name.trim().isEmpty() || name.trim().length() > 80 || name.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("请输入 1 至 80 字的系统名称");
        if (rawAddress == null || rawAddress.trim().isEmpty()) throw new IllegalArgumentException("请输入节点 HTTPS 地址和端口");
        checkTemplate();
        URI address = nodeAddress(rawAddress);
        String key = UUID.nameUUIDFromBytes((address.getHost().toLowerCase(java.util.Locale.ROOT) + ":" + address.getPort()).getBytes(StandardCharsets.UTF_8)).toString();
        byte[] fingerprint = secrets.transact(records -> {
            byte[] known = records.get("fingerprint-" + key);
            if (known != null) return known;
            Path temp = Files.createTempDirectory(privateDirectory, ".node-identity-");
            try {
                PeerIdentity identity = PeerIdentity.loadOrCreate(temp);
                records.put("identity-" + key, Files.readAllBytes(temp.resolve("identity.p12")));
                records.put("fingerprint-" + key, identity.fingerprint());
                return identity.fingerprint();
            } catch (Exception failure) { throw new IOException("无法签发节点身份", failure); }
            finally { Files.deleteIfExists(temp.resolve("identity.p12")); Files.deleteIfExists(temp); }
        });
        return registry.provision(name, address.toString(), fingerprint);
    }

    public void download(String id, OutputStream target) throws IOException {
        CenterNodeRegistry.NodeView entry = registry.node(id);
        if (entry.isRegistered()) throw new IllegalArgumentException("此节点已绑定主控");
        URI address = URI.create(entry.getAddress());
        String key = UUID.nameUUIDFromBytes((address.getHost().toLowerCase(java.util.Locale.ROOT) + ":" + address.getPort()).getBytes(StandardCharsets.UTF_8)).toString();
        byte[] identity = secrets.transact(records -> records.get("identity-" + key));
        if (identity == null) throw new IOException("无法找到节点身份");
        String prefix = "hr-node-" + entry.getId().substring(0,8) + "/";
        try (ZipOutputStream zip = new ZipOutputStream(target)) {
            zip.setLevel(java.util.zip.Deflater.BEST_SPEED);
            for (String f : TEMPLATE_FILES) {
                zip.putNextEntry(new ZipEntry(prefix + f));
                try (InputStream in = openTemplate(f)) {
                    byte[] block = new byte[65536];
                    int count;
                    while ((count = in.read(block)) != -1) zip.write(block, 0, count);
                }
                zip.closeEntry();
            }
            write(zip, prefix + "node-work/machine-channel/identity.p12", identity);
            write(zip, prefix + "node-work/machine-channel/center.sha256", center.fingerprint());
            String script = "#!/bin/sh\nset -eu\numask 077\ncd \"$(dirname \"$0\")\"\nchmod 700 node-work node-work/machine-channel\nchmod 600 node-work/machine-channel/*\nexport HR_TOOLKIT_HOST=${HR_TOOLKIT_HOST:-0.0.0.0}\nexport HR_TOOLKIT_PORT=${HR_TOOLKIT_PORT:-" + address.getPort() + "}\nexec sh deploy/node.sh \"${1:-start}\"\n";
            write(zip, prefix + "node.sh", script.getBytes(StandardCharsets.UTF_8));
        } finally { java.util.Arrays.fill(identity, (byte) 0); }
    }

    private static void write(ZipOutputStream out, String name, byte[] bytes) throws IOException {
        out.putNextEntry(new ZipEntry(name)); out.write(bytes); out.closeEntry();
    }

    private InputStream openTemplate(String name) throws IOException {
        if (!EMBEDDED) return Files.newInputStream(distribution.resolve("node-template").resolve(name), LinkOption.NOFOLLOW_LINKS);
        InputStream input = NodeInstaller.class.getResourceAsStream(BUNDLED + name);
        if (input == null) throw new IOException("主控发行包缺少节点模板 " + name);
        return input;
    }

    public void checkTemplate() throws IOException {
        for (String file : TEMPLATE_FILES) {
            boolean present = EMBEDDED ? NodeInstaller.class.getResource(BUNDLED + file) != null
                    : Files.isRegularFile(distribution.resolve("node-template").resolve(file), LinkOption.NOFOLLOW_LINKS);
            if (!present) throw new IOException("主控安装包缺少节点模板 " + file);
        }
    }

    static URI nodeAddress(String value) {
        try {
            String input = value.trim();
            URI address = URI.create(input.contains("://") ? input : "https://" + input);
            if (address.getPort() == -1 && address.getHost() != null && address.getRawAuthority().equals(address.getHost())
                    && (address.getRawPath().isEmpty() || "/".equals(address.getRawPath())) && address.getQuery() == null && address.getFragment() == null) {
                address = URI.create(address.getScheme() + "://" + address.getHost() + ":18443");
            }
            NodeEnrollmentClient.validateAddress(address);
            return address;
        } catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("请输入服务器地址，可指定端口，例如 10.0.0.12:18443"); }
    }
}
