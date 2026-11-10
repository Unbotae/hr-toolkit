package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.bootstrap.NodeRuntime;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.hrtoolkit.console.platform.center.CenterNodeRuntimeHttpTest.*;

/** Explicit private QA fixture. Never included in a product build or exposed on a public listener. */
public final class CenterUiLinuxMain {
    public static void main(String[] args) throws Exception {
        boolean catalog = args.length == 2 && "--catalog".equals(args[1]);
        boolean history = args.length == 2 && "--history".equals(args[1]);
        if ((args.length != 1 && !catalog && !history) || System.getProperty("user.name").equals("root"))
            throw new IllegalArgumentException("Use the private non-root QA directory");
        Path work = Paths.get(args[0]).toRealPath();
        List<NodeRuntime> nodes = new ArrayList<>();
        List<String> ids = new ArrayList<>(); List<Path> logs = new ArrayList<>();
        CenterRuntime center = CenterRuntime.start(work.resolve("center"), new InetSocketAddress("127.0.0.1", 0),
                new InetSocketAddress("127.0.0.1", 0), "/read-lab", RuntimeEdition.REGULAR);
        ScheduledExecutorService producer = Executors.newSingleThreadScheduledExecutor(task -> { Thread thread = new Thread(task, "qa-log-producer"); thread.setDaemon(true); return thread; });
        AtomicBoolean closed = new AtomicBoolean();
        Runnable close = () -> {
            if (!closed.compareAndSet(false, true)) return;
            producer.shutdownNow();
            for (NodeRuntime node : nodes) node.close();
            try { center.close(); } catch (Exception failure) { System.err.println("QA center shutdown incomplete"); }
        };
        Runtime.getRuntime().addShutdownHook(new Thread(close, "qa-only-shutdown"));
        try {
            String origin = "http://127.0.0.1:"+center.browserPort()+"/read-lab";
            String initial = Files.readAllLines(work.resolve("center/bootstrap-admin.txt"), StandardCharsets.UTF_8).get(1);
            Reply manager = login(origin, "Administrator", initial);
            call(origin, "POST", "/api/account/change-password", JSON.createObjectNode().put("currentPassword", initial).put("newPassword", PASSWORD), manager);
            call(origin, "POST", "/api/account/setup-secondary", JSON.createObjectNode().put("loginPassword", PASSWORD).put("secondaryPassword", "fixture-secondary"), manager);
            for (String label : new String[]{"A", "B"}) {
                Path directory = Files.createDirectory(work.resolve("logs-"+label.toLowerCase(Locale.ROOT)));
                Path log = directory.resolve("运行.log"); logs.add(log);
                StringBuilder text = new StringBuilder();
                for (int i=1; i<=35; i++) text.append(Instant.now()).append(" INFO [read-lab] 节点 ").append(label).append(" 测试日志 ").append(i).append(" · 中文与原始文本验证\n");
                Files.write(log, text.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
                if (catalog && "A".equals(label)) {
                    Path archive = Files.createDirectories(directory.resolve("archive/2026/11/10/rotation"));
                    for (int index = 0; index < 277; index++) {
                        Path file = archive.resolve(String.format(Locale.ROOT, "历史-%03d.log", index));
                        Files.write(file, ("ARCHIVE A 历史日志 " + index + "\n").getBytes(StandardCharsets.UTF_8),
                                StandardOpenOption.CREATE_NEW);
                    }
                }
                if (history && "A".equals(label)) {
                    StringBuilder archive = new StringBuilder();
                    for (int index = 0; index < 1800; index++)
                        archive.append("归档日志 ").append(index).append(" [INFO] 历史验证数据\n");
                    archive.append("历史专用关键字 完整下载末尾\n");
                    Files.write(directory.resolve("历史验证.log"), archive.toString().getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE_NEW);
                }
                Reply invitation = call(origin, "POST", "/api/admin/nodes/invitations", JSON.createObjectNode().put("name", "读取验证 "+label), manager);
                String id = invitation.json.path("nodeId").asText(); ids.add(id);
                Reply enrollment = call(origin, "POST", "/api/admin/nodes/"+id+"/enrollment", JSON.createObjectNode()
                        .put("centerUrl", "https://127.0.0.1:"+center.machinePort()).put("code", invitation.json.path("code").asText()), manager);
                Path config = work.resolve("node-"+label+".json"), scope = work.resolve("scope-"+label+".json");
                Files.write(config, enrollment.body, StandardOpenOption.CREATE_NEW);
                ObjectNode policy = JSON.createObjectNode(); policy.putObject("logRoots").put("application", directory.toString());
                Files.write(scope, JSON.writeValueAsBytes(policy), StandardOpenOption.CREATE_NEW);
                nodes.add(NodeRuntime.start(config, RuntimeEdition.REGULAR, scope, work.resolve("state-"+label)));
            }
            call(origin, "POST", "/api/admin/accounts", JSON.createObjectNode().put("username", "reader").put("initialPassword", "fixture-initial")
                    .set("nodeIds", JSON.valueToTree(ids)), manager, "host.read", "metrics.read", "logs.read");
            readyOperator(origin, "reader");
            producer.scheduleWithFixedDelay(() -> {
                if (history) rotateFixture(work, logs.get(0), producer);
                for (int i=0;i<logs.size();i++) try {
                    Files.write(logs.get(i), (Instant.now()+" INFO [read-lab] 节点 "+(i==0?"A":"B")+" 追加读取验证\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
                } catch (Exception ignored) { }
            }, 2, 2, TimeUnit.SECONDS);
            ObjectNode ready = JSON.createObjectNode().put("browserPort", center.browserPort()).put("machinePort", center.machinePort()).put("basePath", "/read-lab")
                    .put("scope", "private synthetic log fixtures and actual server metrics; no business binding");
            ready.set("nodeIds", JSON.valueToTree(ids));
            Files.write(work.resolve("ui-ready.json"), JSON.writeValueAsBytes(ready), StandardOpenOption.CREATE_NEW);
            System.out.println("PRIVATE_QA_UI_READY");
            new CountDownLatch(1).await();
        } finally { close.run(); }
    }

    private static void rotateFixture(Path work, Path live, ScheduledExecutorService producer) {
        try {
            if (!Files.deleteIfExists(work.resolve("rotate-a.request"))) return;
            Path replacement = live.resolveSibling(".qa-replacement");
            Files.write(replacement, "节点 A 轮转后\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
            Files.move(live, live.resolveSibling("运行-旧.log"));
            producer.schedule(() -> {
                try { Files.move(replacement, live); }
                catch (Exception failure) { System.err.println("QA fixture replacement failed"); }
            }, 2500, TimeUnit.MILLISECONDS);
        } catch (Exception failure) { System.err.println("QA fixture rotation failed"); }
    }
}
