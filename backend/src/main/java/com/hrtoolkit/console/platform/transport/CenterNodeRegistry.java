package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class CenterNodeRegistry {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;
    private final Transport transport;
    private Map<String, Entry> entries;
    private final Map<String, Boolean> online = new java.util.concurrent.ConcurrentHashMap<>();

    public synchronized NodeView provision(String name, String address, byte[] fingerprint) throws IOException {
        if (name == null || name.trim().isEmpty() || name.trim().length() > 80 || name.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("请输入系统名称");
        return prepare(name.trim(), normalizeAddress(address), fingerprint).view();
    }

    public synchronized NodeView node(String id) {
        NodeView view = find(id).view();
        view.online = online.getOrDefault(id, false);
        return view;
    }

    public CenterNodeRegistry(Path file, Transport transport) throws IOException {
        this.file = file.toAbsolutePath().normalize();
        this.transport = transport;
        this.entries = readEntries();
    }

    public synchronized List<NodeView> list() {
        List<NodeView> result = new ArrayList<>(entries.size());
        for (Entry entry : entries.values()) result.add(node(entry.id));
        return result;
    }

    public synchronized Endpoint endpoint(String id) {
        Entry entry = entries.get(id);
        return entry == null || !entry.registered ? null : new Endpoint(entry);
    }

    public NodeView register(String name, String rawAddress, String code) throws IOException {
        if (name == null || name.trim().isEmpty() || name.trim().length() > 80
                || name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请输入 1 至 80 个字符的服务器名称");
        }
        URI address = normalizeAddress(rawAddress);
        NodeEnrollmentCode credentials = NodeEnrollmentCode.parse(code == null ? null : code.trim());
        Arrays.fill(credentials.secret(), (byte) 0);
        byte[] fingerprint = credentials.fingerprint();
        Entry entry = findAddress(address, fingerprint);
        if (entry == null) {
            boolean alreadyBound = verifyNode(address, fingerprint);
            entry = prepare(name.trim(), address, fingerprint);
            if (alreadyBound) return complete(entry.id);
        }
        if (entry.registered) return entry.view();
        int response;
        try {
            response = transport.enroll(address, code.trim());
        } catch (IOException | GeneralSecurityException failure) {
            return recover(entry.id);
        }
        if (response == 204) return complete(entry.id);
        NodeView current = recover(entry.id);
        if (!current.isRegistered() && (response == 403 || response == 409)) {
            throw new IllegalArgumentException("节点拒绝登记，请核对登记码及节点的绑定状态");
        }
        return current;
    }

    private boolean verifyNode(URI address, byte[] fingerprint) {
        int status;
        try {
            status = transport.status(address, fingerprint);
        } catch (IOException | GeneralSecurityException failure) {
            throw new IllegalArgumentException("无法核对节点身份，请确认地址与登记码来自同一服务器", failure);
        }
        if (status != 403 && status != 204) {
            throw new IllegalArgumentException("节点暂时无法登记，请核对节点进程和地址");
        }
        return status == 204;
    }

    public NodeView recover(String id) throws IOException {
        Entry entry = find(id);
        int response;
        try {
            response = transport.status(URI.create(entry.address), entry.fingerprint);
        } catch (IOException | GeneralSecurityException failure) {
            online.put(id, false);
            return node(id);
        }
        online.put(id, response == 204);
        if (response == 204) complete(id);
        return node(id);
    }

    private synchronized Entry findAddress(URI address, byte[] fingerprint) {
        for (Entry entry : entries.values()) {
            if (entry.address.equals(address.toString())) {
                if (!MessageDigest.isEqual(entry.fingerprint, fingerprint)) {
                    throw new IllegalArgumentException("此地址对应的节点证书已变更，请核对服务器身份");
                }
                return entry;
            }
        }
        return null;
    }

    private synchronized Entry prepare(String name, URI address, byte[] fingerprint) throws IOException {
        Entry existing = findAddress(address, fingerprint);
        if (existing != null) return existing;
        Entry pending = new Entry(UUID.randomUUID().toString(), name, address.toString(), fingerprint, false);
        save(pending);
        return pending;
    }

    private synchronized Entry find(String id) {
        Entry entry = entries.get(id);
        if (entry == null) throw new IllegalArgumentException("服务器不存在或已移除");
        return entry;
    }

    private synchronized NodeView complete(String id) throws IOException {
        Entry entry = find(id);
        if (entry.registered) return entry.view();
        Entry registered = new Entry(entry.id, entry.name, entry.address, entry.fingerprint, true);
        save(registered);
        return registered.view();
    }

    private void save(Entry entry) throws IOException {
        Map<String, Entry> update = new LinkedHashMap<>(entries);
        update.put(entry.id, entry);
        byte[] serialized = JSON.writeValueAsBytes(update.values());
        if (serialized.length > MAX_BYTES) throw new IOException("Server inventory exceeds its file size limit");
        if (file.getFileName().toString().endsWith(".vault")) {
            new com.hrtoolkit.console.platform.config.PrivateStore(file).transact(records -> { records.put("registry", serialized); return null; });
        } else PeerIdentity.writePrivateFile(file, serialized);
        entries = update;
    }

    private Map<String, Entry> readEntries() throws IOException {
        Map<String, Entry> result = new LinkedHashMap<>();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return result;
        boolean encrypted = file.getFileName().toString().endsWith(".vault");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || (!encrypted && Files.size(file) > MAX_BYTES)) {
            throw new IOException("Invalid center server inventory");
        }
        byte[] bytes = encrypted ? new com.hrtoolkit.console.platform.config.PrivateStore(file).transact(records -> records.get("registry")) : Files.readAllBytes(file);
        if (bytes == null && encrypted) return result;
        List<Entry> stored = JSON.readValue(bytes, new TypeReference<List<Entry>>() { });
        Map<String, String> addresses = new LinkedHashMap<>();
        if (stored == null) throw new IOException("Empty center server inventory");
        try {
            for (Entry entry : stored) {
                if (entry == null || entry.name == null || !UUID.fromString(entry.id).toString().equals(entry.id)
                        || !normalizeAddress(entry.address).toString().equals(entry.address)
                        || entry.fingerprint == null || entry.fingerprint.length != NodeEnrollmentCode.FINGERPRINT_LENGTH
                        || result.put(entry.id, entry) != null || addresses.put(entry.address, entry.id) != null) {
                    throw new IllegalArgumentException("Invalid or duplicate node");
                }
            }
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw new IOException("Invalid center server inventory", failure);
        }
        return result;
    }

    private static URI normalizeAddress(String raw) {
        try {
            URI address = URI.create(raw == null ? "" : raw.trim());
            NodeEnrollmentClient.validateAddress(address);
            return new URI("https", null, address.getHost().toLowerCase(Locale.ROOT), address.getPort(), null, null, null);
        } catch (IllegalArgumentException | URISyntaxException failure) {
            throw new IllegalArgumentException("请输入 HTTPS 节点地址和端口");
        }
    }

    public interface Transport {
        int enroll(URI address, String code) throws IOException, GeneralSecurityException;
        int status(URI address, byte[] fingerprint) throws IOException, GeneralSecurityException;
    }

    private static final class Entry {
        @JsonProperty final String id;
        @JsonProperty final String name;
        @JsonProperty final String address;
        @JsonProperty final byte[] fingerprint;
        @JsonProperty final boolean registered;

        @JsonCreator
        Entry(@JsonProperty("id") String id, @JsonProperty("name") String name,
              @JsonProperty("address") String address, @JsonProperty("fingerprint") byte[] fingerprint,
              @JsonProperty("registered") boolean registered) {
            this.id = id;
            this.name = name;
            this.address = address;
            this.fingerprint = fingerprint;
            this.registered = registered;
        }

        NodeView view() { return new NodeView(id, name, address, registered); }
    }

    public static final class NodeView {
        private final String id;
        private final String name;
        private final String address;
        private final boolean registered;
        private boolean online;
        public boolean isOnline() { return online; }

        private NodeView(String id, String name, String address, boolean registered) {
            this.id = id;
            this.name = name;
            this.address = address;
            this.registered = registered;
        }

        public String getId() { return id; }
        public String getName() { return name; }
        public String getAddress() { return address; }
        public boolean isRegistered() { return registered; }
    }

    public static final class Endpoint {
        private final Entry entry;

        private Endpoint(Entry entry) { this.entry = entry; }

        public String name() { return entry.name; }
        public URI address() { return URI.create(entry.address); }
        public byte[] fingerprint() { return entry.fingerprint.clone(); }
    }
}
