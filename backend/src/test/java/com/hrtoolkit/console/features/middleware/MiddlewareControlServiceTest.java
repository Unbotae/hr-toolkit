package com.hrtoolkit.console.features.middleware;

import com.hrtoolkit.console.features.records.ExecutionRecordPage;
import com.hrtoolkit.console.features.records.ExecutionRecordFilter;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MiddlewareControlServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void reportsTomcatAndRedisIndependently() {
        ToolkitConfig config = configured();
        FakeRuntime runtime = new FakeRuntime();
        runtime.tomcat = new MiddlewareRuntime.TomcatStatus("RUNNING", 8082, "root", null);
        runtime.redis = new MiddlewareRuntime.RedisStatus("UNREACHABLE", "connection refused");
        MiddlewareControlService service = service(config, runtime, direct());

        MiddlewareControlView view = service.view();

        assertThat(view.getTomcat().getStatus()).isEqualTo("RUNNING");
        assertThat(view.getTomcat().getPort()).isEqualTo(8082);
        assertThat(view.getRedis().getStatus()).isEqualTo("UNREACHABLE");
        assertThat(view.getRedis().getError()).contains("connection refused");
    }

    @Test
    void recordsStageProgressAndFinalExecutionRecord() {
        ToolkitConfig config = configured();
        FakeRuntime runtime = new FakeRuntime();
        runtime.operation = listener -> {
            listener.onStage("TOMCAT", "RUNNING", "Tomcat 已监听 8082");
            listener.onStage("APPLICATION", "RUNNING", "HR 应用已响应");
            listener.onStage("FRONTEND", "SUCCEEDED", "前台入口可访问");
            listener.onLog("Server startup in 42183 ms");
        };
        ExecutionRecordService records = records();
        MiddlewareControlService service = new MiddlewareControlService(
                config, runtime, records, temporaryDirectory.resolve("middleware"), direct(),
                () -> Instant.parse("2026-09-27T02:00:00Z"));

        MiddlewareControlView started = service.startTomcat("RESTART", "admin");

        assertThat(started.getOperation().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(started.getOperation().getStages()).extracting(MiddlewareControlView.Stage::getKey)
                .containsExactly("TOMCAT", "APPLICATION", "FRONTEND");
        assertThat(started.getOperation().getLog()).contains("Server startup");
        ExecutionRecordPage page = records.query(new ExecutionRecordFilter(
                null, null, "MIDDLEWARE", null, null, null, null, 1, 50));
        assertThat(page.getRecords()).hasSize(1);
        assertThat(page.getRecords().get(0).getOperation()).isEqualTo("重启 Tomcat");
        assertThat(page.getRecords().get(0).getResult()).isEqualTo("SUCCEEDED");
    }

    @Test
    void keepsFailureReasonAndLogWhenStartupFails() {
        FakeRuntime runtime = new FakeRuntime();
        runtime.operation = listener -> {
            listener.onStage("TOMCAT", "SUCCEEDED", "Tomcat 已启动");
            listener.onLog("Communications link failure");
            throw new IllegalStateException("HR 应用启动超时");
        };
        MiddlewareControlService service = service(configured(), runtime, direct());

        MiddlewareControlView view = service.startTomcat("START", "admin");

        assertThat(view.getOperation().getStatus()).isEqualTo("FAILED");
        assertThat(view.getOperation().getMessage()).contains("HR 应用启动超时");
        assertThat(view.getOperation().getLog()).contains("Communications link failure");
    }

    @Test
    void rejectsSecondTomcatOperationWhileOneIsRunning() {
        HoldingExecutor executor = new HoldingExecutor();
        MiddlewareControlService service = service(configured(), new FakeRuntime(), executor);
        service.startTomcat("START", "admin");

        assertThat(service.view().getOperation().getStatus()).isEqualTo("RUNNING");
        assertThatThrownBy(() -> service.startTomcat("RESTART", "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("正在执行");
    }

    @Test
    void clearsOnlyConfiguredRedisDatabaseAndRecordsOperation() {
        FakeRuntime runtime = new FakeRuntime();
        ExecutionRecordService records = records();
        MiddlewareControlService service = new MiddlewareControlService(
                configured(), runtime, records, temporaryDirectory.resolve("middleware"), direct(), Instant::now);

        MiddlewareControlView view = service.flushRedis("admin");

        assertThat(runtime.flushedDatabase).isEqualTo(6);
        assertThat(view.getRedis().getLastMessage()).isEqualTo("缓存清理成功");
        assertThat(records.query(new ExecutionRecordFilter(null, null, "MIDDLEWARE", null,
                null, null, null, 1, 50)).getRecords().get(0).getOperation()).isEqualTo("清理 Redis 缓存");
    }

    @Test
    void recordsInterruptedTomcatOperationAfterRestart() {
        Path workDirectory = temporaryDirectory.resolve("middleware-interrupted");
        ExecutionRecordService records = records();
        MiddlewareControlService first = new MiddlewareControlService(configured(), new FakeRuntime(), records,
                workDirectory, new HoldingExecutor(), () -> Instant.parse("2026-09-27T02:00:00Z"));
        first.startTomcat("RESTART", "admin");

        new MiddlewareControlService(configured(), new FakeRuntime(), records, workDirectory, direct(),
                () -> Instant.parse("2026-09-27T02:05:00Z"));

        ExecutionRecordPage page = records.query(new ExecutionRecordFilter(
                null, null, "MIDDLEWARE", null, null, null, null, 1, 50));
        assertThat(page.getRecords()).singleElement().satisfies(record -> {
            assertThat(record.getOperation()).isEqualTo("重启 Tomcat");
            assertThat(record.getResult()).isEqualTo("INTERRUPTED");
            assertThat(record.getErrorCategory()).isEqualTo("INTERRUPTED");
        });
        assertThat(workDirectory.resolve("active-job.json")).doesNotExist();
    }

    private MiddlewareControlService service(ToolkitConfig config, MiddlewareRuntime runtime, Executor executor) {
        return new MiddlewareControlService(config, runtime, records(), temporaryDirectory.resolve("middleware"),
                executor, Instant::now);
    }

    private ExecutionRecordService records() {
        return new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records")));
    }

    private ToolkitConfig configured() {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().setApplicationName("HR3");
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome("/app/hr3/tomcat");
        config.getInitialization().getPaths().setTomcatVerified(true);
        config.getInitialization().setRedisEnabled(true);
        config.getInitialization().setRedisVerified(true);
        config.getInitialization().getRedis().setHost("127.0.0.1");
        config.getInitialization().getRedis().setPort(6381);
        config.getInitialization().getRedis().setDatabase(6);
        config.getInitialization().getRedis().setPassword("secret");
        Path yaml = temporaryDirectory.resolve("application.yml");
        try {
            java.nio.file.Files.write(yaml, "spring.redis: {host: 127.0.0.1, port: 6381, database: 6, password: secret}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException failure) { throw new AssertionError(failure); }
        config.getInitialization().setApplicationConfigPath(yaml.toString());
        return config;
    }

    private static Executor direct() { return Runnable::run; }

    private interface Operation { void run(MiddlewareRuntime.OperationListener listener) throws Exception; }

    private static final class FakeRuntime implements MiddlewareRuntime {
        TomcatStatus tomcat = new TomcatStatus("STOPPED", 8082, "appuser", null);
        RedisStatus redis = new RedisStatus("RUNNING", null);
        Operation operation = listener -> { };
        int flushedDatabase = -1;

        @Override public TomcatStatus tomcatStatus(ToolkitConfig config) { return tomcat; }
        @Override public RedisStatus redisStatus(ToolkitConfig.Redis config) { return redis; }
        @Override public void operateTomcat(ToolkitConfig config, String action, OperationListener listener) throws Exception {
            operation.run(listener);
        }
        @Override public void flushRedis(ToolkitConfig.Redis config) { flushedDatabase = config.getDatabase(); }
    }

    private static final class HoldingExecutor implements Executor {
        @Override public void execute(Runnable command) { }
    }
}
