package com.hrtoolkit.console.features.middleware;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TomcatLifecycleTest {
    @TempDir Path temporary;

    Path home() throws Exception {
        Path home = temporary.resolve("tomcat");
        Files.createDirectories(home.resolve("conf"));
        Files.write(
                home.resolve("conf/server.xml"),
                "<Server port=\"8005\"><Service><Connector port=\"8080\" protocol=\"HTTP/1.1\"/></Service></Server>"
                        .getBytes(StandardCharsets.UTF_8));
        return home;
    }

    @Test
    void existingInactiveServiceUsesSystemctlAndNeverScripts() throws Exception {
        Fake p = new Fake(home());
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        lifecycle.start(
                start -> {
                    throw new AssertionError("script invoked");
                });
        assertThat(p.commands).contains("systemctl start hr5-sc-tomcat.service");
        assertThat(p.time).isGreaterThanOrEqualTo(3500);
    }

    @Test
    void loadedTransientServiceAlsoDiscoveredAndActiveStartDoesNotDuplicate() throws Exception {
        Fake p = new Fake(home());
        p.installed = "";
        p.running = true;
        new TomcatLifecycle(p.home, p)
                .start(
                        start -> {
                            throw new AssertionError("script invoked");
                        });
        assertThat(p.running).isTrue();
    }

    @Test
    void stopWaitsForAllProcessesAndBothPorts() throws Exception {
        Fake p = new Fake(home());
        p.running = true;
        p.lingeringUntil = 1500;
        new TomcatLifecycle(p.home, p)
                .stop(
                        start -> {
                            throw new AssertionError("script invoked");
                        });
        assertThat(p.time).isGreaterThanOrEqualTo(1500);
        assertThat(p.commands).contains("systemctl stop hr5-sc-tomcat.service");
    }

    @Test
    void stopFailsWhenHttpOrShutdownPortStillOwned() throws Exception {
        Fake p = new Fake(home());
        p.running = true;
        p.foreignPort = 8005;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(() -> lifecycle.stop(start -> {})).hasMessageContaining("停止超时");
    }

    @Test
    void foreignHttpListenerPreventsAnyStart() throws Exception {
        Fake p = new Fake(home());
        p.foreignPort = 8080;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(() -> lifecycle.start(start -> {})).hasMessageContaining("端口占用");
        assertThat(p.commands).doesNotContain("systemctl start hr5-sc-tomcat.service");
    }

    @Test
    void restartDuringStartCommandIsNotMissed() throws Exception {
        Fake p = new Fake(home());
        p.restartAt = 0;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(() -> lifecycle.start(start -> {})).hasMessageContaining("自动重启");
    }

    @Test
    void restartDuringStabilityFails() throws Exception {
        Fake p = new Fake(home());
        p.restartAt = 1500;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(() -> lifecycle.start(start -> {})).hasMessageContaining("自动重启");
    }

    @Test
    void failedOrAutoRestartingStateNeverPasses() throws Exception {
        Fake p = new Fake(home());
        p.failOnStart = true;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(() -> lifecycle.start(start -> {})).hasMessageContaining("启动失败");
    }

    @Test
    void oneshotIsRejectedBeforeMutation() throws Exception {
        Fake p = new Fake(home());
        p.type = "oneshot";
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("oneshot");
    }

    @Test
    void deniedInventoryAndFailedMutationNeverFallBackToScripts() throws Exception {
        Fake p = new Fake(home());
        p.denyInventory = true;
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("denied");
        p.denyInventory = false;
        p.denyStart = true;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(
                        () ->
                                lifecycle.start(
                                        start -> {
                                            throw new AssertionError("script invoked");
                                        }))
                .hasMessageContaining("nonzero");
    }

    @Test
    void duplicateServiceAndScopeAmbiguityAreRejected() throws Exception {
        Fake p = new Fake(home());
        p.secondUnit = true;
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("多个服务");
        p.secondUnit = false;
        p.running = true;
        p.cgroup = "0::/user.slice/custom-managed.scope";
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("scope");
    }

    @Test
    void staleProcessOutsideServiceIsRejected() throws Exception {
        Fake p = new Fake(home());
        p.running = true;
        p.cgroup = "0::/unmanaged";
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("服务外");
    }

    @Test
    void duplicateProcessAfterStartFails() throws Exception {
        Fake p = new Fake(home());
        p.duplicate = true;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(() -> lifecycle.start(start -> {})).hasMessageContaining("多个相同");
    }

    @Test
    void mainPidAndCgroupMustMatch() throws Exception {
        Fake p = new Fake(home());
        p.wrongMainPid = true;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(() -> lifecycle.start(start -> {})).hasMessageContaining("启动超时");
        p.wrongMainPid = false;
        p.running = false;
        p.cgroup = "0::/different.service";
        assertThatThrownBy(() -> lifecycle.start(start -> {})).hasMessageContaining("cgroup");
    }

    @Test
    void nativeScriptDeploymentWithoutServicesRetainsSupport() throws Exception {
        Fake p = new Fake(home());
        p.installed = "";
        p.loaded = "";
        p.noService = true;
        p.cgroup = "0::/unmanaged";
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThat(lifecycle.managedUnit()).isNull();
        List<Boolean> invoked = new ArrayList<Boolean>();
        lifecycle.start(
                start -> {
                    invoked.add(start);
                    p.running = start;
                });
        lifecycle.stop(
                start -> {
                    invoked.add(start);
                    p.running = start;
                });
        assertThat(invoked).containsExactly(true, false);
    }

    @Test
    void identifiesExactScriptPathAndEnvironmentFileAndRejectsSharedHomeBase() throws Exception {
        Fake p = new Fake(home());
        p.exec = "{ path=" + p.home.resolve("bin/startup.sh") + " ; argv[]=... ; }";
        p.env = "";
        assertThat(new TomcatLifecycle(p.home, p).managedUnit()).isEqualTo("hr5-sc-tomcat.service");
        p.exec = "{ path=" + p.home.resolve("bin/startup.sh") + "-other ; }";
        assertThat(new TomcatLifecycle(p.home, p).managedUnit()).isNull();
        p.env = "CATALINA_HOME=" + p.home + " CATALINA_BASE=/different";
        assertThat(new TomcatLifecycle(p.home, p).managedUnit()).isNull();
        p.env = "";
        p.envFiles = "/test/tomcat.env (ignore_errors=no)";
        assertThat(new TomcatLifecycle(p.home, p).managedUnit()).isEqualTo("hr5-sc-tomcat.service");
    }

    @Test
    void exactBaseAndNulSeparatedArgumentsSupportSpaces() throws Exception {
        Path root = temporary.resolve("tomcat with spaces");
        Files.createDirectories(root);
        String command =
                "java\0-Dcatalina.base="
                        + root
                        + "\0org.apache.catalina.startup.Bootstrap\0start\0";
        assertThat(TomcatLifecycle.matches(command, root)).isTrue();
        assertThat(TomcatLifecycle.matches(command.replace(root.toString(), root + "-other"), root))
                .isFalse();
    }

    @Test
    void inheritedToolkitCgroupSupportsRepeatedLegacyStartStop() throws Exception {
        Fake p = new Fake(home());
        p.env = "";
        p.wrongMainPid = true;
        p.executionGroup = p.cgroup;
        p.running = true;
        for (int i = 0; i < 2; i++) {
            TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
            assertThat(lifecycle.managedUnit()).isNull();
            lifecycle.stop(start -> p.running = start);
            lifecycle = new TomcatLifecycle(p.home, p);
            lifecycle.start(start -> p.running = start);
        }
        assertThat(p.commands)
                .doesNotContain(
                        "systemctl stop hr5-sc-tomcat.service",
                        "systemctl start hr5-sc-tomcat.service");
    }

    @Test
    void manualSessionScopeAllowsScriptsButExplicitTargetServiceRemainsAuthoritative()
            throws Exception {
        Fake p = new Fake(home());
        p.env = "";
        p.cgroup = "0::/user.slice/session-42.scope";
        p.executionGroup = "0::/user.slice/session-43.scope";
        p.running = true;
        assertThat(new TomcatLifecycle(p.home, p).managedUnit()).isNull();
        p.env = "CATALINA_BASE=" + p.home;
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("服务外");
    }

    @Test
    void missingDuplicateOrIncompleteServicePropertiesRefuseDiscovery() throws Exception {
        Fake p = new Fake(home());
        p.corruptShow = "";
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("查询不完整");
        p.corruptShow = p.status("hr5-sc-tomcat.service").replace("Type=forking\n", "");
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("缺少属性");
        p.corruptShow = p.status("hr5-sc-tomcat.service") + "MainPID=777\n";
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("重复属性");
    }

    @Test
    void systemdArrayPropertiesMayRepeatAndEmptyArraysHaveNoRows() throws Exception {
        Fake p = new Fake(home());
        String raw =
                p.status("hr5-sc-tomcat.service").replace("EnvironmentFiles=\n", "")
                        + "ExecStart={ path=/first ; }\nExecStart={ path=/second ; }\n"
                        + "EnvironmentFiles=/one (ignore_errors=yes)\nEnvironmentFiles=/two (ignore_errors=no)\n";
        assertThat(TomcatLifecycle.parseServices(raw).get(0).get("ExecStart"))
                .contains("/first", "/second");
        p.corruptShow = p.status("hr5-sc-tomcat.service").replace("EnvironmentFiles=\n", "");
        assertThat(new TomcatLifecycle(p.home, p).managedUnit()).isEqualTo("hr5-sc-tomcat.service");
    }

    @Test
    void javaTerminationMayLeaveFailedServiceWithNoLiveProcessOrPorts() throws Exception {
        Fake p = new Fake(home());
        p.running = true;
        p.stoppedFailed = true;
        new TomcatLifecycle(p.home, p)
                .stop(
                        start -> {
                            throw new AssertionError("script invoked");
                        });
        assertThat(p.running).isFalse();
    }

    @Test
    void finalReceiptDetectsRestartDuringLongApplicationLoading() throws Exception {
        Fake p = new Fake(home());
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        lifecycle.start(
                start -> {
                    throw new AssertionError("script invoked");
                });
        p.restartAt = p.time + 1000L;
        assertThatThrownBy(lifecycle::verifyRunning).hasMessageContaining("自动重启");
    }

    @Test
    void httpReadinessAllowsShutdownListenerAfterColdApplicationDeployment() throws Exception {
        Fake p = new Fake(home());
        p.shutdownAvailableAt = 300000L;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        lifecycle.start(
                start -> {
                    throw new AssertionError("script invoked");
                });
        assertThat(p.time).isLessThan(120000L);
        p.time = 300000L;
        lifecycle.verifyRunning();
    }

    @Test
    void lateForeignShutdownListenerInvalidatesOriginalStartupReceipt() throws Exception {
        Fake p = new Fake(home());
        p.shutdownAvailableAt = 300000L;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        lifecycle.start(
                start -> {
                    throw new AssertionError("script invoked");
                });
        p.foreignPort = 8005;
        assertThatThrownBy(lifecycle::verifyRunning).hasMessageContaining("不属于目标进程");
    }

    @Test
    void manualStartResetsHistoricalRestartCounterButActiveStartPreservesIt() throws Exception {
        Fake p = new Fake(home());
        p.historicalRestarts = 20L;
        new TomcatLifecycle(p.home, p).start(start -> {});
        assertThat(p.historicalRestarts).isZero();
        p.historicalRestarts = 20L;
        new TomcatLifecycle(p.home, p).start(start -> {});
        assertThat(p.historicalRestarts).isEqualTo(20L);
    }

    @Test
    void newRestartInsideManualStartFailsEvenAfterHistoricalCounterReset() throws Exception {
        Fake p = new Fake(home());
        p.historicalRestarts = 20L;
        p.restartAt = 0L;
        TomcatLifecycle lifecycle = new TomcatLifecycle(p.home, p);
        assertThatThrownBy(() -> lifecycle.start(start -> {})).hasMessageContaining("自动重启");
    }

    @Test
    void matchingCatalinaEnvironmentNeverAuthorizesStoppingOwnRuntimeService() throws Exception {
        Fake p = new Fake(home());
        p.executionGroup = p.cgroup + "/toolkit-worker.scope";
        assertThatThrownBy(() -> new TomcatLifecycle(p.home, p)).hasMessageContaining("工具箱自身");
        assertThat(p.commands).doesNotContain("systemctl stop hr5-sc-tomcat.service");
    }

    @Test
    void failedNativeCommandDoesNotExposeCapturedEnvironmentValues() throws Exception {
        ProcessBuilder command = fixtureCommand("secret", temporary.resolve("unused"));
        assertThatThrownBy(() -> TomcatLifecycle.NativePlatform.execute(command))
                .hasMessageContaining("命令失败")
                .hasMessageNotContaining("fixture-password-should-never-be-logged");
    }

    @Test
    void interruptStopsDirectCommandAndPreservesInterruptFlag() throws Exception {
        Path heartbeat = temporary.resolve("heartbeat");
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                TomcatLifecycle.NativePlatform.execute(
                                        fixtureCommand("heartbeat", heartbeat));
                            } catch (Throwable exception) {
                                error.set(exception);
                                interrupted.set(Thread.currentThread().isInterrupted());
                            }
                        });
        worker.start();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!Files.exists(heartbeat) && System.nanoTime() < deadline) Thread.sleep(20L);
        assertThat(Files.exists(heartbeat)).isTrue();
        worker.interrupt();
        worker.join(3000L);
        assertThat(worker.isAlive()).isFalse();
        assertThat(error.get()).isInstanceOf(InterruptedException.class);
        assertThat(interrupted.get()).isTrue();
        long bytes = Files.size(heartbeat);
        Thread.sleep(200L);
        assertThat(Files.size(heartbeat)).isEqualTo(bytes);
    }

    private static ProcessBuilder fixtureCommand(String mode, Path file) throws Exception {
        String executable =
                System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")
                        ? "java.exe"
                        : "java";
        String java = Paths.get(System.getProperty("java.home"), "bin", executable).toString();
        String classes =
                Paths.get(
                                CommandFixture.class
                                        .getProtectionDomain()
                                        .getCodeSource()
                                        .getLocation()
                                        .toURI())
                        .toString();
        return new ProcessBuilder(
                java, "-cp", classes, CommandFixture.class.getName(), mode, file.toString());
    }

    public static final class CommandFixture {
        public static void main(String[] args) throws Exception {
            if ("secret".equals(args[0])) {
                System.out.println("Environment=PASSWORD=fixture-password-should-never-be-logged");
                System.exit(7);
            }
            Path file = Paths.get(args[1]);
            for (int i = 0; i < 100; i++) {
                Files.write(
                        file, new byte[] {1}, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                Thread.sleep(50L);
            }
        }
    }

    static final class Fake implements TomcatLifecycle.Platform {
        final Path home;
        long time;
        boolean running,
                denyInventory,
                denyStart,
                secondUnit,
                duplicate,
                wrongMainPid,
                failOnStart,
                noService,
                stoppedFailed;
        long restartAt = Long.MAX_VALUE, lingeringUntil, shutdownAvailableAt, historicalRestarts;
        int foreignPort;
        String installed = "hr5-sc-tomcat.service enabled\n",
                loaded = "hr5-sc-tomcat.service loaded inactive dead fixture\n",
                type = "forking",
                env,
                envFiles = "",
                exec = "";
        String cgroup = "0::/system.slice/hr5-sc-tomcat.service";
        String executionGroup = "";
        String corruptShow;
        final List<String> commands = new ArrayList<String>();

        Fake(Path home) {
            this.home = home;
            env = "CATALINA_BASE=" + home;
        }

        public String command(List<String> command) throws Exception {
            String joined = String.join(" ", command);
            commands.add(joined);
            if (command.contains("list-unit-files")) {
                if (denyInventory) throw new IllegalStateException("denied");
                return installed + (secondUnit ? "other.service enabled\n" : "");
            }
            if (command.contains("list-units")) return loaded;
            if (command.contains("show") && corruptShow != null) return corruptShow;
            if (command.contains("show"))
                return noService
                        ? ""
                        : status("hr5-sc-tomcat.service")
                                + (secondUnit ? "\n" + status("other.service") : "");
            if (command.contains("start")) {
                if (denyStart) throw new IllegalStateException("nonzero");
                if (!running) historicalRestarts = 0L;
                running = true;
                return "";
            }
            if (command.contains("stop")) {
                running = false;
                return "";
            }
            throw new AssertionError(joined);
        }

        String status(String id) {
            return "Id="
                    + id
                    + "\nLoadState=loaded\nActiveState="
                    + (running
                            ? (failOnStart ? "failed" : "active")
                            : (stoppedFailed ? "failed" : "inactive"))
                    + "\nSubState="
                    + (running ? (failOnStart ? "auto-restart" : "running") : "dead")
                    + "\nType="
                    + type
                    + "\nMainPID="
                    + (running ? (wrongMainPid ? 999 : 42) : 0)
                    + "\nControlGroup=/system.slice/hr5-sc-tomcat.service\nNRestarts="
                    + (historicalRestarts + (running && time >= restartAt ? 1 : 0))
                    + "\nExecStart="
                    + exec
                    + "\nEnvironment="
                    + env
                    + "\nEnvironmentFiles="
                    + envFiles
                    + "\n";
        }

        public List<TomcatLifecycle.ProcessInfo> processes() {
            List<TomcatLifecycle.ProcessInfo> result = new ArrayList<TomcatLifecycle.ProcessInfo>();
            if (running || time < lingeringUntil) {
                result.add(process(42));
                if (duplicate) result.add(process(43));
            }
            return result;
        }

        TomcatLifecycle.ProcessInfo process(long pid) {
            return new TomcatLifecycle.ProcessInfo(
                    pid,
                    "java -Dcatalina.base=" + home + " org.apache.catalina.startup.Bootstrap start",
                    cgroup);
        }

        public Map<Integer, Set<Long>> listeners() {
            Map<Integer, Set<Long>> result = new HashMap<Integer, Set<Long>>();
            if (running || time < lingeringUntil) {
                result.put(8080, Collections.singleton(42L));
                if (time >= shutdownAvailableAt) result.put(8005, Collections.singleton(42L));
            }
            if (foreignPort != 0) result.put(foreignPort, Collections.singleton(999L));
            return result;
        }

        public String readFile(Path file) {
            return "CATALINA_BASE=" + home;
        }

        public String currentCgroup() {
            return executionGroup;
        }

        public long now() {
            return time;
        }

        public void sleep(long duration) {
            time += duration;
        }
    }
}
