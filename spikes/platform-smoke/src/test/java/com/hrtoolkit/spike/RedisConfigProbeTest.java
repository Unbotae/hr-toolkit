package com.hrtoolkit.spike;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import redis.clients.jedis.Jedis;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class RedisConfigProbeTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("SKIP RedisConfigProbeTest requires application.yml");
            return;
        }
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected application.yml");
        }
        RedisConfig config = readUniqueRedis(Paths.get(args[0]));
        verifyRedis(config);
        System.out.println("PASS RedisConfigProbeTest database=" + config.database);
    }

    private static void verifyRedis(RedisConfig config) throws Exception {
        Jedis jedis = new Jedis(config.host, config.port, 5000);
        String key = "hr-toolkit:validation:" + UUID.randomUUID().toString();
        try {
            if (config.password != null && !config.password.isEmpty()) {
                jedis.auth(config.password);
            }
            jedis.select(config.database);
            if (!"PONG".equalsIgnoreCase(jedis.ping())) {
                throw new AssertionError("Redis PING did not return PONG");
            }
            jedis.setex(key, 30, "ok");
            if (!"ok".equals(jedis.get(key))) {
                throw new AssertionError("Redis temporary key round trip failed");
            }
        } finally {
            try {
                jedis.del(key);
            } finally {
                jedis.close();
            }
        }
    }

    private static RedisConfig readUniqueRedis(Path config) throws Exception {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);
        List<RedisConfig> candidates = new ArrayList<RedisConfig>();
        try (InputStream input = Files.newInputStream(config)) {
            for (Object document : new Yaml(new SafeConstructor(options)).loadAll(input)) {
                collectRedisConfigs(document, candidates);
            }
        }
        LinkedHashMap<String, RedisConfig> unique = new LinkedHashMap<String, RedisConfig>();
        for (RedisConfig candidate : candidates) {
            unique.put(candidate.host + ":" + candidate.port + "/" + candidate.database, candidate);
        }
        if (unique.size() != 1) {
            throw new AssertionError("Expected one effective Redis configuration, found " + unique.size());
        }
        return unique.values().iterator().next();
    }

    private static void collectRedisConfigs(Object value, List<RedisConfig> candidates) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if ("redis".equalsIgnoreCase(String.valueOf(entry.getKey()))
                        && entry.getValue() instanceof Map) {
                    RedisConfig parsed = parseRedis((Map<?, ?>) entry.getValue());
                    if (parsed != null) {
                        candidates.add(parsed);
                    }
                }
                collectRedisConfigs(entry.getValue(), candidates);
            }
        } else if (value instanceof Iterable) {
            for (Object child : (Iterable<?>) value) {
                collectRedisConfigs(child, candidates);
            }
        }
    }

    private static RedisConfig parseRedis(Map<?, ?> map) {
        String host = scalar(map, "host");
        int port = integer(scalar(map, "port"), -1);
        String password = scalar(map, "password");
        int database = integer(scalar(map, "database"), 0);
        String address = findScalar(map, "address");
        if ((host == null || port <= 0) && address != null) {
            try {
                URI uri = URI.create(address);
                host = uri.getHost();
                port = uri.getPort();
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        if (password == null) {
            password = findScalar(map, "password");
        }
        if (host == null || host.isEmpty() || port <= 0) {
            return null;
        }
        return new RedisConfig(host, port, database, password == null ? "" : password);
    }

    private static String findScalar(Object value, String key) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            String direct = scalar(map, key);
            if (direct != null) {
                return direct;
            }
            for (Object child : map.values()) {
                String found = findScalar(child, key);
                if (found != null) {
                    return found;
                }
            }
        } else if (value instanceof Iterable) {
            for (Object child : (Iterable<?>) value) {
                String found = findScalar(child, key);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String scalar(Map<?, ?> map, String key) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (key.equalsIgnoreCase(String.valueOf(entry.getKey()))
                    && entry.getValue() != null
                    && !(entry.getValue() instanceof Map)
                    && !(entry.getValue() instanceof Iterable)) {
                return String.valueOf(entry.getValue());
            }
        }
        return null;
    }

    private static int integer(String value, int fallback) {
        if (value == null || value.trim().isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static final class RedisConfig {
        private final String host;
        private final int port;
        private final int database;
        private final String password;

        private RedisConfig(String host, int port, int database, String password) {
            this.host = host;
            this.port = port;
            this.database = database;
            this.password = password;
        }
    }
}
