package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.Proxy;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenanceProcessTest {
    @TempDir Path directory;

    @Test
    void forwardsOnlyTheRequestedArchiveKindToThePackageWorker() throws Exception {
        Path config = directory.resolve("toolkit.yml");
        new YamlConfigStore(config).save(ToolkitConfig.defaults());
        String path = "/api/packages/records/00000000-0000-0000-0000-000000000001/file";
        String owner = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        try (MaintenanceProcess worker = MaintenanceProcess.start(config, Files.createDirectory(directory.resolve("work")))) {
            assertThatThrownBy(() -> worker.packageUpgrade("GET", path, "kind=WAR", "operator", owner, new byte[0]))
                    .hasMessageContaining("程序包记录不存在");
            assertThatThrownBy(() -> worker.packageUpgrade("GET", path, "kind=WAR&offset=1", "operator", owner, new byte[0]))
                    .hasMessageContaining("程序包升级请求无效");
        }
    }

    @Test
    void wakesTheObserverToRevokeOneWindowWhileTheWorkerStaysAvailable() throws Exception {
        Path config = directory.resolve("observer.yml");
        ToolkitConfig fixture = ToolkitConfig.defaults();
        fixture.setInitializationState("READY");
        fixture.getInitialization().setDatabaseVerified(true);
        fixture.getInitialization().getDatabase().setType("DM");
        new YamlConfigStore(config).save(fixture);
        Path work = Files.createDirectory(directory.resolve("observer-work"));
        String revoked = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String other = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        try (MaintenanceProcess worker = MaintenanceProcess.start(config, work)) {
            assertThat(worker.sqlDebug(revoked, "fixture-operator", "view", null).path("total").asInt()).isZero();
            worker.discardSqlDebug(revoked);
            IllegalArgumentException rejection = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (rejection == null && System.nanoTime() < deadline) {
                try {
                    worker.sqlDebug(revoked, "fixture-operator", "view", null);
                    Thread.sleep(25);
                } catch (IllegalArgumentException denied) {
                    rejection = denied;
                }
            }
            assertThat(rejection).hasMessageContaining("授权");
            assertThat(worker.sqlDebug(other, "fixture-operator", "view", null).path("total").asInt()).isZero();
            assertThat(worker.isAlive()).isTrue();
        }
    }

    @Test
    void startsASeparateWorkerAndCallsTheOriginalMiddlewareService() throws Exception {
        Path config = directory.resolve("toolkit.yml");
        ToolkitConfig fixture = ToolkitConfig.defaults();
        fixture.getInitialization().getRedis().setHost("fixture.invalid");
        fixture.getInitialization().getRedis().setPort(16385);
        new YamlConfigStore(config).save(fixture);

        Path work = Files.createDirectory(directory.resolve("node-work"));
        MaintenanceProcess worker = MaintenanceProcess.start(config, work);
        try {
            assertThat(worker.isAlive()).isTrue();
            assertThat(work.resolve("maintenance")).isDirectory();
            assertThat(worker.middlewareStatus().path("redis").path("host").asText())
                    .isEqualTo("fixture.invalid");
            assertThat(worker.middlewareStatus().path("redis").path("port").asInt()).isEqualTo(16385);
            assertThat(worker.middlewareStatus().path("tomcat").path("status").asText())
                    .isEqualTo("UNAVAILABLE");

            HttpURLConnection unauthorized = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + worker.port() + "/middleware").openConnection(Proxy.NO_PROXY);
            unauthorized.setConnectTimeout(2000);
            unauthorized.setReadTimeout(2000);
            try {
                assertThat(unauthorized.getResponseCode()).isEqualTo(403);
            } finally {
                unauthorized.disconnect();
            }
        } finally {
            worker.close();
        }
        assertThat(worker.isAlive()).isFalse();
        assertThatThrownBy(worker::middlewareStatus).isInstanceOf(java.io.IOException.class);
    }

    @Test
    void passesOnlyTheBoundRedisDatabaseToTheOriginalOperationAndPersistsItsRecord() throws Exception {
        Path config = directory.resolve("redis.yml");
        Path work = Files.createDirectory(directory.resolve("redis-work"));
        ExecutorService redisFixture = Executors.newSingleThreadExecutor();
        try (ServerSocket listener = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(6000);
            ToolkitConfig fixture = ToolkitConfig.defaults();
            fixture.getInitialization().setRedisEnabled(true);
            fixture.getInitialization().setRedisVerified(true);
            fixture.getInitialization().getRedis().setHost("127.0.0.1");
            fixture.getInitialization().getRedis().setPort(listener.getLocalPort());
            fixture.getInitialization().getRedis().setDatabase(4);
            Path yaml = directory.resolve("application.yml");
            String spring = "spring.redis: {host: 127.0.0.1, port: " + listener.getLocalPort() + ", database: 4}\n";
            String redisson = "spring.redis.redisson.config: |\n  singleServerConfig:\n    address: redis://127.0.0.1:"
                    + listener.getLocalPort() + "\n    database: 4\n  codec: !<example.CustomCodec> {}\n";
            Files.write(yaml, (spring + redisson).getBytes(StandardCharsets.UTF_8));
            fixture.getInitialization().setApplicationConfigPath(yaml.toString());
            new YamlConfigStore(config).save(fixture);
            Future<List<String>> commands = redisFixture.submit(() -> {
                List<String> seen = new ArrayList<>();
                for (String reply : Arrays.asList("+OK\r\n", "+PONG\r\n")) {
                    try (Socket client = listener.accept()) {
                        client.setSoTimeout(3000);
                        BufferedReader input = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                        assertThat(input.readLine()).isEqualTo("*2");
                        assertThat(input.readLine()).isEqualTo("$6");
                        assertThat(input.readLine()).isEqualTo("SELECT");
                        assertThat(input.readLine()).isEqualTo("$1");
                        seen.add(input.readLine());
                        client.getOutputStream().write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                        assertThat(input.readLine()).isEqualTo("*1");
                        assertThat(input.readLine()).startsWith("$");
                        seen.add(input.readLine());
                        client.getOutputStream().write(reply.getBytes(StandardCharsets.US_ASCII));
                    }
                }
                return seen;
            });
            try (MaintenanceProcess worker = MaintenanceProcess.start(config, work)) {
                assertThat(worker.flushRedis("fixture-operator").path("redis").path("lastMessage").asText())
                        .isEqualTo("缓存清理成功");
                assertThat(commands.get(6, TimeUnit.SECONDS)).containsExactly("4", "FLUSHDB", "4", "PING");
                for (String database : Arrays.asList("5", "bad", "'${DB:4}'")) {
                    Files.write(yaml, ("spring.redis: {host: 127.0.0.1, port: " + listener.getLocalPort()
                            + ", database: " + database + "}").getBytes(StandardCharsets.UTF_8));
                    assertThatThrownBy(() -> worker.flushRedis("fixture-operator")).hasMessageContaining("Redis 目标未确认");
                }
                Files.write(yaml, (spring + redisson.replace("database: 4", "database: 5")).getBytes(StandardCharsets.UTF_8));
                assertThatThrownBy(() -> worker.flushRedis("fixture-operator")).hasMessageContaining("Redis 目标未确认");
                Path rebound = directory.resolve("rebound.yml");
                byte[] explicit = ("spring.redis: {host: 127.0.0.1, port: " + listener.getLocalPort()
                        + ", database: 4}").getBytes(StandardCharsets.UTF_8);
                Files.write(yaml, explicit);
                Files.write(rebound, explicit);
                fixture.getInitialization().setApplicationConfigPath(rebound.toString());
                new YamlConfigStore(config).save(fixture);
                assertThatThrownBy(() -> worker.flushRedis("fixture-operator")).hasMessageContaining("Redis 绑定已变化");
                listener.setSoTimeout(200);
                assertThatThrownBy(listener::accept).isInstanceOf(java.net.SocketTimeoutException.class);
            }
            assertThat(new JsonExecutionRecordRepository(work.resolve("records")).load()).singleElement()
                    .satisfies(record -> {
                        assertThat(record.getResult()).isEqualTo("SUCCEEDED");
                        assertThat(record.getExecutor()).isEqualTo("fixture-operator");
                        assertThat(record.getOperation()).isEqualTo("清理 Redis 缓存");
                    });
        } finally {
            redisFixture.shutdownNow();
        }
    }

    @Test
    void rejectsStartupWhenNodeConfigurationIsMissing() throws Exception {
        Path work = Files.createDirectory(directory.resolve("unconfigured"));
        assertThatThrownBy(() -> MaintenanceProcess.start(directory.resolve("absent.yml"), work))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("维护进程");
    }
}
