package com.hrtoolkit.console.features.middleware;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/** Resolves ownership before any mutation, then verifies the same ownership through start/stop. */
final class TomcatLifecycle {
    interface Platform {
        String command(List<String> command) throws Exception;

        List<ProcessInfo> processes() throws Exception;

        Map<Integer, Set<Long>> listeners() throws Exception;

        default String currentCgroup() throws Exception {
            return "";
        }

        default String readFile(Path file) throws Exception {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        }

        long now();

        void sleep(long millis) throws Exception;
    }

    static final class ProcessInfo {
        final long pid;
        final String commandLine;
        final String cgroup;

        ProcessInfo(long pid, String commandLine, String cgroup) {
            this.pid = pid;
            this.commandLine = commandLine;
            this.cgroup = cgroup;
        }
    }

    private final Path home;
    private final Platform platform;
    private final String executionGroup;
    private final Set<Integer> ports;
    private final Set<Integer> httpPorts;
    private final String unit;
    private final String group;
    private static final long STABILITY = 3500L;
    private long verifiedPid = -1L;
    private long verifiedRestarts = -1L;

    TomcatLifecycle(Path home, Platform platform) throws Exception {
        this.home = home.toRealPath();
        this.platform = platform;
        executionGroup = platform.currentCgroup().trim();
        httpPorts = new LinkedHashSet<Integer>();
        ports = readPorts(this.home, httpPorts);
        List<ProcessInfo> processes = matching();
        boolean systemd = Files.isDirectory(Paths.get("/run/systemd/system"));
        // Injected platforms also describe whether a service manager exists, avoiding
        // host-dependent tests.
        if (platform instanceof NativePlatform) {
            if (!systemd) {
                rejectManagedProcesses(processes);
                unit = null;
                group = null;
                return;
            }
        }
        String files =
                platform.command(
                        Arrays.asList(
                                "systemctl",
                                "list-unit-files",
                                "--type=service",
                                "--all",
                                "--no-legend",
                                "--no-pager"));
        String loaded =
                platform.command(
                        Arrays.asList(
                                "systemctl",
                                "list-units",
                                "--type=service",
                                "--all",
                                "--plain",
                                "--no-legend",
                                "--no-pager"));
        Set<String> units = new TreeSet<String>();
        inventory(files, units);
        inventory(loaded, units);
        for (ProcessInfo process : processes) {
            for (String segment : process.cgroup.split("[/\\n]")) {
                if (managedScope(segment) && !inherited(process))
                    throw failure("目标进程由 scope 管理，无法安全确定服务");
                if (segment.endsWith(".service")) units.add(segment);
            }
        }
        List<String> query =
                new ArrayList<String>(
                        Arrays.asList(
                                "systemctl",
                                "show",
                                "--all",
                                "--no-pager",
                                "--property=Id,LoadState,ActiveState,SubState,Type,MainPID,ControlGroup,NRestarts,ExecStart,Environment,EnvironmentFiles"));
        query.addAll(units);
        List<Map<String, String>> services =
                units.isEmpty()
                        ? Collections.<Map<String, String>>emptyList()
                        : parseServices(platform.command(query));
        if (services.size() != units.size()) throw failure("服务清单查询不完整，拒绝脚本回退");
        Map<String, String> selected = null;
        boolean unreadableServiceEnvironment = false;
        for (Map<String, String> service : services) {
            // Empty array properties (ExecStart/EnvironmentFiles) have no output rows even
            // with --all. Environment is a scalar and must always be present.
            requireProperties(service, "Environment");
            boolean owned = false;
            String control = service.get("ControlGroup");
            if (control != null && !control.isEmpty())
                for (ProcessInfo process : processes)
                    if (inGroup(process.cgroup, control)) owned = true;
            boolean identified = owned && processes.stream().anyMatch(process ->
                    String.valueOf(process.pid).equals(service.get("MainPID")));
            if (!identified) {
                try {
                    identified = identifies(service);
                } catch (java.nio.file.AccessDeniedException inaccessible) {
                    if (owned && !inGroup(executionGroup, control)) throw inaccessible;
                    unreadableServiceEnvironment = true;
                }
            }
            if (owned && !identified) {
                boolean mainMatches = false;
                for (ProcessInfo process : processes)
                    if (process.pid == number(service, "MainPID")) mainMatches = true;
                if (!mainMatches) {
                    for (ProcessInfo process : processes) {
                        if (inGroup(process.cgroup, control) && !inherited(process)) {
                            throw failure("目标进程与其他服务共享 cgroup，无法明确管理归属");
                        }
                    }
                    // A script started by this toolkit inherits its execution cgroup. It does
                    // not turn the toolkit/SSH service into the Tomcat service.
                    owned = false;
                }
            }
            if (owned || identified) {
                if (control != null && !control.isEmpty() && inGroup(executionGroup, control)) {
                    throw failure("目标服务包含工具箱自身的执行 cgroup，拒绝操作");
                }
                if (!"loaded".equals(service.get("LoadState")))
                    throw failure("目标服务未正常加载：" + service.get("Id"));
                if (selected != null && !selected.get("Id").equals(service.get("Id")))
                    throw failure("多个服务关联同一 Tomcat，拒绝操作");
                selected = service;
            }
        }
        if (selected == null) {
            if (processes.isEmpty() && unreadableServiceEnvironment) {
                throw failure("Tomcat 当前未运行，无法从可读取的服务配置确认启动方式");
            }
            rejectManagedProcesses(processes);
            unit = null;
            group = null;
        } else {
            unit = selected.get("Id");
            group = selected.get("ControlGroup");
            if (!unit.matches("[A-Za-z0-9_.@:\\\\-]+\\.service")) throw failure("服务标识无效");
            if ("oneshot".equals(selected.get("Type"))) throw failure("不支持 oneshot Tomcat 服务");
            for (ProcessInfo process : processes)
                if (group == null || group.isEmpty() || !inGroup(process.cgroup, group))
                    throw failure("发现服务外的重复 Tomcat 进程：" + process.pid);
        }
    }

    String managedUnit() {
        return unit;
    }

    void stop(RunnableScript script) throws Exception {
        boolean portsAlreadyFree = portsFree();
        if (unit == null) {
            if (matching().isEmpty()) {
                if (portsAlreadyFree) return;
                throw failure("目标端口仍在使用，未识别到可停止的 Tomcat 进程");
            }
            script.run(false);
        } else {
            platform.command(Arrays.asList("systemctl", "stop", unit));
        }
        long deadline = platform.now() + 60000L;
        while (platform.now() < deadline) {
            boolean stopped = matching().isEmpty() && portsFree();
            if (unit != null) {
                Map<String, String> status = status();
                stopped &=
                        ("inactive".equals(status.get("ActiveState"))
                                        || "failed".equals(status.get("ActiveState")))
                                && number(status, "MainPID") == 0L;
            }
            if (stopped) {
                verifiedPid = -1L;
                return;
            }
            platform.sleep(250L);
        }
        throw failure("Tomcat 停止超时：进程或监听端口仍未释放");
    }

    void start(RunnableScript script) throws Exception {
        verifiedPid = -1L;
        long restarts = -1L;
        List<ProcessInfo> existing = matching();
        if (unit == null) {
            if (!existing.isEmpty()) {
                verifyStable(null, -1L);
                return;
            }
            if (!portsFree()) throw failure("Tomcat 端口已被其他进程占用");
            script.run(true);
        } else {
            Map<String, String> initial = status();
            // An explicit start of an inactive/failed unit resets systemd's historical
            // restart counter. An already active unit keeps its original counter.
            restarts =
                    "active".equals(initial.get("ActiveState")) ? number(initial, "NRestarts") : 0L;
            if (!"active".equals(initial.get("ActiveState"))
                    && !"inactive".equals(initial.get("ActiveState"))
                    && !"failed".equals(initial.get("ActiveState")))
                throw failure("Tomcat 服务正在切换或重启，拒绝启动");
            if (!"active".equals(initial.get("ActiveState"))
                    && (!existing.isEmpty() || !portsFree())) throw failure("启动前存在残留进程或端口占用");
            platform.command(Arrays.asList("systemctl", "start", unit));
        }
        verifyStable(unit, restarts);
    }

    int httpPort() {
        return httpPorts.iterator().next();
    }

    void checkRunning() throws Exception {
        List<ProcessInfo> processes = matching();
        if (processes.size() != 1 || processes.get(0).pid != verifiedPid)
            throw failure("HR 应用加载期间 Tomcat PID 改变或退出");
    }

    void verifyRunning() throws Exception {
        if (verifiedPid <= 0) throw failure("Tomcat 尚无已验证的启动记录");
        verifyStable(unit, verifiedRestarts);
    }

    interface RunnableScript {
        void run(boolean start) throws Exception;
    }

    private void verifyStable(String service, long restartBaseline) throws Exception {
        long deadline = platform.now() + 120000L, stableSince = -1L, stablePid = -1L;
        while (platform.now() < deadline) {
            List<ProcessInfo> values = matching();
            if (values.size() > 1) throw failure("发现多个相同 catalina.base 的 Tomcat 进程");
            long pid = values.isEmpty() ? 0L : values.get(0).pid;
            if (verifiedPid > 0 && pid != verifiedPid) throw failure("HR 应用加载期间 Tomcat PID 改变或退出");
            boolean ready = pid > 0;
            if (service != null) {
                Map<String, String> status = status();
                if (number(status, "NRestarts") != restartBaseline)
                    throw failure("Tomcat 服务发生自动重启");
                if ("failed".equals(status.get("ActiveState"))
                        || "auto-restart".equals(status.get("SubState")))
                    throw failure("Tomcat 服务启动失败或正在自动重启");
                ready &=
                        "active".equals(status.get("ActiveState"))
                                && "running".equals(status.get("SubState"))
                                && number(status, "MainPID") == pid;
                String currentGroup = status.get("ControlGroup");
                if (pid > 0
                        && (currentGroup == null
                                || currentGroup.isEmpty()
                                || !inGroup(values.get(0).cgroup, currentGroup)))
                    throw failure("Tomcat 进程不属于目标服务 cgroup");
            }
            Map<Integer, Set<Long>> sockets = platform.listeners();
            for (Integer port : ports) {
                Set<Long> owners = sockets.get(port);
                if (owners != null && !owners.equals(Collections.singleton(pid)))
                    throw failure("Tomcat 端口 " + port + " 的监听不属于目标进程");
            }
            // Tomcat opens the shutdown listener after webapp deployment, which may take
            // much longer than HTTP connector readiness during an HR cold start.
            for (Integer port : httpPorts)
                ready &= Collections.singleton(pid).equals(sockets.get(port));
            if (ready) {
                if (stableSince < 0) {
                    stableSince = platform.now();
                    stablePid = pid;
                } else if (stablePid != pid) throw failure("稳定观察期间 Tomcat PID 改变");
                if (platform.now() - stableSince >= STABILITY) {
                    verifiedPid = pid;
                    verifiedRestarts = restartBaseline;
                    return;
                }
            } else {
                if (stableSince >= 0) throw failure("稳定观察期间 Tomcat 状态失效");
            }
            platform.sleep(250L);
        }
        throw failure("Tomcat 启动超时，未确认唯一进程及监听归属");
    }

    private Map<String, String> status() throws Exception {
        List<Map<String, String>> values =
                parseServices(
                        platform.command(
                                Arrays.asList(
                                        "systemctl",
                                        "show",
                                        "--all",
                                        unit,
                                        "--no-pager",
                                        "--property=Id,LoadState,ActiveState,SubState,Type,MainPID,ControlGroup,NRestarts")));
        if (values.size() != 1
                || !unit.equals(values.get(0).get("Id"))
                || !"loaded".equals(values.get(0).get("LoadState"))) throw failure("无法读取目标服务状态");
        return values.get(0);
    }

    private boolean portsFree() throws Exception {
        Map<Integer, Set<Long>> values = platform.listeners();
        for (Integer port : ports) if (values.containsKey(port)) return false;
        return true;
    }

    private List<ProcessInfo> matching() throws Exception {
        List<ProcessInfo> result = new ArrayList<ProcessInfo>();
        for (ProcessInfo process : platform.processes())
            if (matches(process.commandLine, home)) result.add(process);
        return result;
    }

    static boolean matches(String command, Path home) {
        if (command == null) return false;
        List<String> args =
                command.indexOf('\0') >= 0
                        ? Arrays.asList(command.split(String.valueOf('\0')))
                        : words(command);
        if (!args.contains("org.apache.catalina.startup.Bootstrap")) return false;
        String base = null, installation = null;
        for (String arg : args) {
            if (arg.startsWith("-Dcatalina.base=")) base = arg.substring(16);
            if (arg.startsWith("-Dcatalina.home=")) installation = arg.substring(16);
        }
        return samePath(base != null ? base : installation, home);
    }

    private boolean identifies(Map<String, String> service) throws Exception {
        String env = decode(service.get("Environment"));
        String exec = decode(service.get("ExecStart"));
        String envFiles = decode(service.get("EnvironmentFiles"));
        Matcher files =
                Pattern.compile("(?:^|\\s)(/[^;]*?)\\s+\\(ignore_errors=(yes|no)\\)")
                        .matcher(envFiles);
        while (files.find()) {
            Path file = Paths.get(files.group(1));
            try {
                for (String line : platform.readFile(file).split("\\r?\\n"))
                    if (!line.trim().startsWith("#")) env += " " + line;
            } catch (NoSuchFileException exception) {
                if (!"yes".equals(files.group(2))) throw exception;
            }
        }
        String base = null, installation = null;
        for (String word : words(env)) {
            if (word.startsWith("CATALINA_BASE=")) base = word.substring(14);
            if (word.startsWith("CATALINA_HOME=")) installation = word.substring(14);
        }
        // Explicit base is authoritative even when several instances share one installation.
        Matcher properties =
                Pattern.compile("-Dcatalina\\.(base|home)=([^\\s;\"]+)").matcher(exec + " " + env);
        while (properties.find()) {
            if ("base".equals(properties.group(1))) base = properties.group(2);
            else installation = properties.group(2);
        }
        if (base != null) return samePath(base, home);
        if (installation != null) return samePath(installation, home);
        for (String script : Arrays.asList("startup.sh", "catalina.sh")) {
            String path = home.resolve("bin").resolve(script).toString();
            if (Pattern.compile("(?<![^\\s=;{])" + Pattern.quote(path) + "(?=[\\s;} ]|$)")
                    .matcher(exec)
                    .find()) return true;
        }
        return false;
    }

    private boolean inherited(ProcessInfo process) {
        return !executionGroup.isEmpty() && executionGroup.equals(process.cgroup.trim());
    }

    private void rejectManagedProcesses(List<ProcessInfo> processes) {
        for (ProcessInfo process : processes) {
            if (inherited(process)) continue;
            for (String segment : process.cgroup.split("[/\n]")) {
                if (segment.endsWith(".service") || managedScope(segment)) {
                    throw failure("无法明确关联目标进程的 systemd 服务，拒绝脚本回退");
                }
            }
        }
    }

    private static boolean managedScope(String name) {
        // systemd-logind assigns a session scope to interactive/manual shell commands as well.
        return name.endsWith(".scope") && !name.matches("session-(?:c)?[0-9]+\\.scope");
    }

    static boolean inGroup(String raw, String group) {
        for (String line : raw.split("\\n")) {
            int colon = line.lastIndexOf(':');
            String path = line.substring(colon + 1);
            if (path.equals(group) || path.startsWith(group + "/")) return true;
        }
        return false;
    }

    private static boolean samePath(String value, Path home) {
        if (value == null || value.isEmpty()) return false;
        try {
            Path path = Paths.get(value);
            if (!path.isAbsolute()) return false;
            if (Files.exists(path)) path = path.toRealPath();
            return path.toAbsolutePath().normalize().equals(home.toAbsolutePath().normalize());
        } catch (Exception e) {
            return false;
        }
    }

    static List<String> words(String value) {
        List<String> result = new ArrayList<String>();
        StringBuilder word = new StringBuilder();
        char quote = 0;
        boolean escape = false;
        for (char c : value.toCharArray()) {
            if (escape) {
                word.append(c);
                escape = false;
            } else if (c == '\\') {
                word.append(c);
            } else if (quote != 0) {
                if (c == quote) quote = 0;
                else word.append(c);
            } else if (c == '\'' || c == '"') quote = c;
            else if (Character.isWhitespace(c)) {
                if (word.length() > 0) {
                    result.add(word.toString());
                    word.setLength(0);
                }
            } else word.append(c);
        }
        if (escape) word.append('\\');
        if (word.length() > 0) result.add(word.toString());
        return result;
    }

    private static String decode(String text) {
        if (text == null) return "";
        Matcher matcher = Pattern.compile("\\\\x([0-9A-Fa-f]{2})").matcher(text);
        StringBuffer output = new StringBuffer();
        while (matcher.find())
            matcher.appendReplacement(
                    output,
                    Matcher.quoteReplacement(
                            String.valueOf((char) Integer.parseInt(matcher.group(1), 16))));
        matcher.appendTail(output);
        return output.toString();
    }

    private static void inventory(String raw, Set<String> units) {
        for (String line : raw.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            String name = trimmed.split("\\s+")[0];
            if (name.endsWith(".service") && !name.endsWith("@.service")) units.add(name);
        }
    }

    static List<Map<String, String>> parseServices(String raw) {
        List<Map<String, String>> result = new ArrayList<Map<String, String>>();
        Map<String, String> entry = new HashMap<String, String>();
        for (String line : (raw + "\n\n").split("\\r?\\n", -1)) {
            if (line.trim().isEmpty()) {
                if (!entry.isEmpty()) {
                    requireProperties(
                            entry,
                            "Id",
                            "LoadState",
                            "ActiveState",
                            "SubState",
                            "Type",
                            "MainPID",
                            "ControlGroup",
                            "NRestarts");
                    result.add(entry);
                    entry = new HashMap<String, String>();
                }
            } else {
                int equal = line.indexOf('=');
                if (equal <= 0) throw failure("服务查询返回无法解析的内容");
                String key = line.substring(0, equal);
                String value = line.substring(equal + 1);
                if (entry.containsKey(key)) {
                    // systemctl emits these array properties once per configured item.
                    if (!"ExecStart".equals(key) && !"EnvironmentFiles".equals(key)) {
                        throw failure("服务查询返回重复属性：" + key);
                    }
                    value = entry.get(key) + "\n" + value;
                }
                entry.put(key, value);
            }
        }
        return result;
    }

    private static void requireProperties(Map<String, String> entry, String... keys) {
        for (String key : keys) {
            if (!entry.containsKey(key)) throw failure("服务查询缺少属性：" + key);
        }
    }

    private static long number(Map<String, String> map, String key) {
        try {
            return Long.parseLong(map.get(key));
        } catch (Exception e) {
            throw failure("无法读取服务属性：" + key);
        }
    }

    private static IllegalStateException failure(String message) {
        return new IllegalStateException(message);
    }

    private static Set<Integer> readPorts(Path home, Set<Integer> http) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setExpandEntityReferences(false);
        Document document =
                factory.newDocumentBuilder().parse(home.resolve("conf/server.xml").toFile());
        Set<Integer> result = new LinkedHashSet<Integer>();
        addPort(document.getDocumentElement().getAttribute("port"), result, true);
        NodeList connectors = document.getElementsByTagName("Connector");
        for (int i = 0; i < connectors.getLength(); i++) {
            Element connector = (Element) connectors.item(i);
            String raw = connector.getAttribute("port");
            addPort(raw, result, false);
            if (!connector.getAttribute("protocol").toUpperCase(Locale.ROOT).contains("AJP"))
                addPort(raw, http, false);
        }
        if (http.isEmpty()) throw failure("无法识别 Tomcat HTTP 端口");
        return result;
    }

    private static void addPort(String raw, Set<Integer> values, boolean disabledAllowed) {
        if (disabledAllowed && "-1".equals(raw)) return;
        try {
            int port = Integer.parseInt(raw);
            if (port < 1 || port > 65535) throw new NumberFormatException();
            values.add(port);
        } catch (Exception e) {
            throw failure("无法明确识别 Tomcat 端口：" + raw);
        }
    }

    static final class NativePlatform implements Platform {
        public String currentCgroup() throws Exception {
            return readFile(Paths.get("/proc/self/cgroup"));
        }

        public String command(List<String> args) throws Exception {
            return execute(new ProcessBuilder(args));
        }

        static String execute(ProcessBuilder builder) throws Exception {
            final int limit = 4 * 1024 * 1024;
            Path output = Files.createTempFile("hr-tomcat-command-", ".out");
            Process process = null;
            boolean restoreInterrupt = false;
            String executable = Paths.get(builder.command().get(0)).getFileName().toString();
            try {
                // A private file avoids a reader blocked indefinitely by a descendant that
                // inherited stdout. Polling bounds both command duration and captured output.
                process = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start();
                process.getOutputStream().close();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    if (Files.size(output) >= limit) throw failure("命令输出超过限制：" + executable);
                    if (System.nanoTime() >= deadline) throw failure("命令执行超时：" + executable);
                }
                if (Files.size(output) >= limit) throw failure("命令输出超过限制：" + executable);
                if (process.exitValue() != 0) {
                    // Discovery may print every service Environment, including secrets.
                    // Never attach raw captured stdout/stderr to a failure or log message.
                    throw failure("命令失败 (" + process.exitValue() + ")：" + executable);
                }
                try (InputStream input = Files.newInputStream(output)) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count =
                                    input.read(
                                            buffer,
                                            0,
                                            Math.min(buffer.length, limit - bytes.size())))
                            > 0) {
                        bytes.write(buffer, 0, count);
                        if (bytes.size() >= limit) throw failure("命令输出超过限制：" + executable);
                    }
                    return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
                }
            } catch (InterruptedException exception) {
                restoreInterrupt = true;
                throw exception;
            } finally {
                if (process != null && process.isAlive()) {
                    process.destroyForcibly();
                    try {
                        process.waitFor(1000, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException exception) {
                        restoreInterrupt = true;
                    }
                }
                try {
                    Files.deleteIfExists(output);
                } catch (IOException exception) {
                    // Windows may retain an inherited file handle until its owner exits.
                    // The file is private and is retried when the toolkit JVM exits.
                    output.toFile().deleteOnExit();
                }
                if (restoreInterrupt) Thread.currentThread().interrupt();
            }
        }

        public List<ProcessInfo> processes() throws Exception {
            List<ProcessInfo> result = new ArrayList<ProcessInfo>();
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(Paths.get("/proc"))) {
                for (Path entry : entries) {
                    String name = entry.getFileName().toString();
                    if (!name.matches("[0-9]+")) continue;
                    try {
                        String cmd =
                                new String(
                                        Files.readAllBytes(entry.resolve("cmdline")),
                                        StandardCharsets.UTF_8);
                        if (!cmd.isEmpty())
                            result.add(
                                    new ProcessInfo(
                                            Long.parseLong(name),
                                            cmd,
                                            new String(
                                                    Files.readAllBytes(entry.resolve("cgroup")),
                                                    StandardCharsets.UTF_8)));
                    } catch (NoSuchFileException | java.nio.file.AccessDeniedException ignored) {
                    }
                }
            }
            return result;
        }

        public Map<Integer, Set<Long>> listeners() throws Exception {
            String ss = "ss";
            for (String directory : Arrays.asList("/usr/sbin", "/usr/bin", "/sbin", "/bin")) {
                Path executable = Paths.get(directory, "ss");
                if (Files.isExecutable(executable)) {
                    ss = executable.toString();
                    break;
                }
            }
            String output = command(Arrays.asList(ss, "-H", "-ltnp"));
            Map<Integer, Set<Long>> result = new HashMap<Integer, Set<Long>>();
            for (String line : output.split("\\r?\\n")) {
                if (line.trim().isEmpty()) continue;
                String[] fields = line.trim().split("\\s+");
                if (fields.length < 5) throw failure("无法解析监听端口");
                String address = fields[3];
                int colon = address.lastIndexOf(':');
                if (colon < 0) throw failure("无法解析监听地址");
                int port = Integer.parseInt(address.substring(colon + 1));
                Set<Long> owners = result.get(port);
                if (owners == null) {
                    owners = new HashSet<Long>();
                    result.put(port, owners);
                }
                Matcher matcher = Pattern.compile("pid=([0-9]+)").matcher(line);
                if (!matcher.find()) owners.add(-1L);
                else do { owners.add(Long.parseLong(matcher.group(1))); } while (matcher.find());
            }
            return result;
        }

        public long now() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        }

        public void sleep(long millis) throws Exception {
            Thread.sleep(millis);
        }
    }
}
