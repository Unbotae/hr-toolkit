package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** Launches the pinned UpdTab runner for a locally bound database. */
public final class UpdTabNodeRuntime {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT);
    private static final String CONFIG = "runner-database.json";
    private static final String LOG = "updtab.log";
    private static final int LOG_LIMIT = 8 * 1024 * 1024;
    private static final String[][] RUNTIME = {
            {"app/updtab-runner.jar", "40d62bee8b5d01d3e161e8a75723c7acdbfbe8d4a0ffb7c50028098c5079d069"},
            {"lib/Dm8JdbcDriver16-8.1.1.49.jar", "bfae3318a1136c79ce9026ce78ff96a9c8aa6d4259fe4eb299e010370200c378"},
            {"lib/slf4j-api-2.0.13.jar", "e7c2a48e8515ba1f49fa637d57b4e2f590b3f5bd97407ac699c3aa5efb1204a9"},
            {"lib/slf4j-simple-2.0.13.jar", "3153fe1d689cffb94f1530b58470c306685ba68844de8857116e3b6ebb81d9f7"},
            {"lib/snakeyaml-2.3.jar", "63a76fe66b652360bd4c2c107e6f0258daa7d4bb492008ba8c26fcd230ff9146"},
            {"lib/sqlite-jdbc-3.45.3.0.jar", "cd55db695548e9b1ba38070109f809052e9ed377256f6218b9e4cd4ee603ab55"}
    };

    private static final String[] MYSQL_DRIVER = {"lib/mysql-connector-j-8.0.33.jar",
            "e2a3b2fc726a1ac64e998585db86b30fa8bf3f706195b78bb77c5f99bf877bd9"};

    private final Path runtime;
    private final LocalDatabaseLock.Engine engine;
    private final String[][] runtimeFiles;

    public static final class Target {
        private final UpdTabNodeRuntime runner;
        private final LocalDatabaseLock lock;
        private final int port;
        private final String schema;
        private final String username;
        private final String password;

        public Target(Path runtime, LocalDatabaseLock lock, LocalDatabaseLock.Engine engine, int port,
                      String schema, String username, String password) throws IOException {
            this.runner = new UpdTabNodeRuntime(runtime, engine);
            this.lock = java.util.Objects.requireNonNull(lock);
            this.port = port;
            this.schema = schema;
            this.username = username;
            this.password = password;
            lock.verifyUpgradeTarget(engine, port, schema);
            runner.verifyRuntime();
        }

        public MaintenanceResult execute(MaintenanceDispatch dispatch, Path source, Path jobs, BooleanSupplier eligible) {
            boolean[] executionUncertain = {false};
            MaintenanceResult.Outcome outcome;
            try {
                if (dispatch.getOperation() != MaintenanceTaskRequest.Operation.DATABASE_UPGRADE) {
                    throw new IOException("Expected database upgrade dispatch");
                }
                LocalDatabaseLock.requireUpgradeEligibility(eligible);
                UUID task = UUID.fromString(dispatch.getTaskId());
                Path job = Files.createDirectory(jobs.resolve(task.toString()),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                com.fasterxml.jackson.databind.JsonNode request = dispatch.getUpdate();
                long size = request.path("sizeBytes").longValue();
                boolean dryRun = request.path("dryRun").booleanValue();
                int exit = withStagedRelease(source, job, size, eligible, release ->
                        runner.execute(lock, task, port, schema, username, password, job, release,
                        size, request.path("sha256").textValue(),
                        LocalDateTime.parse(request.path("begin").textValue(), DATE),
                        LocalDateTime.parse(request.path("end").textValue(), DATE),
                        dryRun, eligible, () -> executionUncertain[0] = true),
                        () -> !executionUncertain[0] || Files.isRegularFile(job.resolve("updtab.exit"), LinkOption.NOFOLLOW_LINKS));
                outcome = exit == 0 ? MaintenanceResult.Outcome.SUCCEEDED : MaintenanceResult.Outcome.FAILED_SAFE;
            } catch (IOException | RuntimeException failure) {
                outcome = executionUncertain[0] ? MaintenanceResult.Outcome.UNKNOWN : MaintenanceResult.Outcome.FAILED_SAFE;
            }
            return MaintenanceResult.databaseUpgrade(dispatch.getTaskId(), dispatch.getDispatchId(), outcome, null);
        }

        public com.fasterxml.jackson.databind.node.ObjectNode review(MaintenanceDispatch dispatch, Path jobs,
                                                                      String reference) throws IOException {
            UUID task = UUID.fromString(dispatch.getTaskId());
            Path job = jobs.resolve(task.toString());
            if (!job.equals(job.toRealPath()) || !Files.isDirectory(job, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Original database upgrade job is unavailable");
            }
            Path exitFile = job.resolve("updtab.exit");
            if (!Files.isRegularFile(exitFile, LinkOption.NOFOLLOW_LINKS) || Files.size(exitFile) > 12
                    || !Files.notExists(job.resolve(CONFIG), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Database upgrade exit has not been confirmed");
            }
            String exit = new String(Files.readAllBytes(exitFile), StandardCharsets.US_ASCII);
            if (!exit.matches("(0|[1-9][0-9]{0,2})\\n")) throw new IOException("Invalid database upgrade exit evidence");
            try (LocalDatabaseLock.Lease lease = lock.tryAcquire(runner.engine, port, schema)
                    .orElseThrow(() -> new IOException("Database operation already in progress"))) {
                lease.archiveUpgradeMarker(task, reference);
            }
            return JSON.createObjectNode().put("taskId", dispatch.getTaskId())
                    .put("dispatchId", dispatch.getDispatchId()).put("executorNodeId", dispatch.getExecutorNodeId())
                    .put("operation", dispatch.getOperation().name()).put("centerEpoch", dispatch.getCenterEpoch())
                    .put("executorRevision", dispatch.getExecutorRevision())
                    .put("executorTargetId", dispatch.getExecutorTargetId()).put("resourceId", dispatch.getResourceId())
                    .put("scopeFingerprint", dispatch.getScopeFingerprint()).put("inspectionReference", reference);
        }
    }

    static int withStagedRelease(Path source, Path job, long size, BooleanSupplier eligible, StagedUpgrade upgrade,
                                 BooleanSupplier cleanupSafe)
            throws IOException {
        Path release = job.resolve("UpdTabSql.db");
        FileChannel staged = createPrivate(release);
        try {
            try (FileChannel output = staged; InputStream input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                byte[] block = new byte[65536];
                int count;
                while ((count = input.read(block)) != -1) {
                    LocalDatabaseLock.requireUpgradeEligibility(eligible);
                    size -= count;
                    if (size < 0) throw new IOException("Staged UpdTab file exceeded the authorized size");
                    ByteBuffer buffer = ByteBuffer.wrap(block, 0, count);
                    while (buffer.hasRemaining()) output.write(buffer);
                }
                if (size != 0) throw new IOException("Staged UpdTab file is shorter than authorized");
            }
            return upgrade.run(release);
        } finally {
            try {
                if (cleanupSafe.getAsBoolean()) Files.deleteIfExists(release);
            } catch (IOException cleanup) {
                org.slf4j.LoggerFactory.getLogger(UpdTabNodeRuntime.class)
                        .warn("Could not remove the staged UpdTab copy for task {}", job.getFileName());
            }
        }
    }

    @FunctionalInterface
    interface StagedUpgrade {
        int run(Path release) throws IOException;
    }

    UpdTabNodeRuntime(Path runtime) {
        this(runtime, LocalDatabaseLock.Engine.DM);
    }

    UpdTabNodeRuntime(Path runtime, LocalDatabaseLock.Engine engine) {
        if (!runtime.isAbsolute() || !runtime.equals(runtime.normalize())) {
            throw new IllegalArgumentException("Expected an absolute normalized UpdTab runtime path");
        }
        this.runtime = runtime;
        this.engine = java.util.Objects.requireNonNull(engine);
        this.runtimeFiles = RUNTIME.clone();
        if (isMysql()) runtimeFiles[1] = MYSQL_DRIVER;
    }

    void verifyRuntime() throws IOException {
        for (String[] entry : runtimeFiles) {
            Path file = runtime.resolve(entry[0]);
            for (Path directory = file.getParent(); directory != null; directory = directory.getParent()) {
                requireRootOwned(directory, true);
            }
            requireRootOwned(file, false);
            if (!entry[1].equals(sha256(file, Long.MAX_VALUE, () -> true))) {
                throw new IOException("Unexpected UpdTab JAR: " + entry[0]);
            }
        }
    }

    int execute(LocalDatabaseLock lock, UUID task, int port, String schema, String username, String password,
                Path directory, Path release, long releaseSize, String releaseDigest,
                LocalDateTime begin, LocalDateTime end, boolean dryRun, BooleanSupplier eligible, Runnable launching)
            throws IOException {
        LocalDatabaseLock.requireUpgradeEligibility(eligible);
        verifyRuntime();
        if ((!isMysql() && !schema.equals(username)) || !directory.isAbsolute() || !directory.equals(directory.normalize())
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS)
                .equals(PosixFilePermissions.fromString("rwx------"))
                || !directory.equals(release.getParent()) || !Files.isRegularFile(release, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a private job directory, staged release and matching database account");
        }
        verifyRelease(release, releaseSize, releaseDigest, eligible);
        ProcessBuilder command = command(directory, release, begin, end, dryRun);
        Path config = directory.resolve(CONFIG);
        byte[] credentials = JSON.writeValueAsBytes(Collections.singletonMap("spring",
                Collections.singletonMap("datasource", datasource(port, schema, username, password))));
        try (LocalDatabaseLock.Lease lease = lock.tryAcquire(engine, port, schema)
                .orElseThrow(() -> new IOException("Database operation already in progress"))) {
            if (lease.hasPending()) throw new IOException("Database operation needs recovery");
            FileChannel configFile = createPrivate(config);
            try (FileChannel file = configFile) {
                writeAndSync(file, credentials);
                try (FileChannel log = createPrivate(directory.resolve(LOG))) {
                    return lease.runUpgradeProcess(task, command, eligible, launching,
                            stream -> captureOutput(stream, log, LOG_LIMIT), exit -> {
                        try (FileChannel result = createPrivate(directory.resolve("updtab.exit"))) {
                            writeAndSync(result, (exit + "\n").getBytes(StandardCharsets.US_ASCII));
                        }
                        Files.delete(config);
                        try (FileChannel job = FileChannel.open(directory, StandardOpenOption.READ,
                                LinkOption.NOFOLLOW_LINKS)) {
                            job.force(true);
                        }
                        log.force(true);
                        if (exit != 0 && !dryRun) throw new IOException("Database upgrade requires verification");
                        return exit;
                    });
                }
            } finally {
                // Unknown outcomes leave recovery evidence in the private job directory.
                if (!lease.hasPending()) Files.deleteIfExists(config);
            }
        } finally {
            Arrays.fill(credentials, (byte) 0);
        }
    }

    Map<String, String> datasource(int port, String schema, String username, String password) {
        LocalDatabaseLock.targetName(engine, port, schema);
        Map<String, String> datasource = new LinkedHashMap<>();
        datasource.put("url", isMysql() ? "jdbc:mysql://127.0.0.1:" + port + "/" + schema + "?allowLoadLocalInfile=false"
                : "jdbc:dm://127.0.0.1:" + port);
        datasource.put("username", username);
        datasource.put("password", password);
        datasource.put("driver-class-name", isMysql() ? "com.mysql.cj.jdbc.Driver" : "dm.jdbc.driver.DmDriver");
        return datasource;
    }

    private boolean isMysql() {
        return engine == LocalDatabaseLock.Engine.MYSQL;
    }
    static void verifyRelease(Path release, long size, String digest, BooleanSupplier eligible) throws IOException {
        if (size <= 0 || !Files.isRegularFile(release, LinkOption.NOFOLLOW_LINKS)
                || Files.size(release) != size || !sha256(release, size, eligible).equals(digest)) {
            throw new IOException("Staged UpdTab file does not match the authorized source");
        }
    }

    ProcessBuilder command(Path directory, Path release, LocalDateTime begin, LocalDateTime end, boolean dryRun) {
        if (begin == null || end == null || end.isBefore(begin) || begin.getNano() != 0 || end.getNano() != 0) {
            throw new IllegalArgumentException("Expected an ordered UpdTab date range with second precision");
        }
        String classpath = Arrays.stream(runtimeFiles).map(entry -> runtime.resolve(entry[0]).toString())
                .collect(Collectors.joining(java.io.File.pathSeparator));
        List<String> args = new ArrayList<>(Arrays.asList(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dfile.encoding=UTF-8", "-cp", classpath, "com.longshine.updtab.UpdTabRunner",
                "--db", release.toString(), "--config", directory.resolve(CONFIG).toString(), "--type", isMysql() ? "mysql" : "dm",
                "--begin", DATE.format(begin), "--end", DATE.format(end)));
        if (dryRun) args.add("--dry-run");
        else args.addAll(Arrays.asList("--ignore-existing-object-errors", "--continue-on-error"));
        ProcessBuilder command = new ProcessBuilder(args).directory(directory.toFile())
                .redirectInput(Paths.get("/dev/null").toFile())
                .redirectErrorStream(true);
        command.environment().clear();
        return command;
    }

    static void captureOutput(InputStream stream, FileChannel log, int limit) throws IOException {
        byte[] block = new byte[8192];
        int remaining = limit;
        boolean truncated = false;
        IOException failure = null;
        int count;
        while ((count = stream.read(block)) != -1) {
            if (failure != null) continue;
            int length = Math.min(remaining, count);
            try {
                ByteBuffer buffer = ByteBuffer.wrap(block, 0, length);
                while (buffer.hasRemaining()) log.write(buffer);
                remaining -= length;
                truncated |= count > length;
            } catch (IOException writeFailure) {
                failure = writeFailure;
            }
        }
        if (failure != null) throw failure;
        if (truncated) {
            ByteBuffer notice = StandardCharsets.US_ASCII.encode("\n[UpdTab output truncated]\n");
            while (notice.hasRemaining()) log.write(notice);
        }
    }

    private static FileChannel createPrivate(Path path) throws IOException {
        return FileChannel.open(path, new HashSet<>(Arrays.asList(StandardOpenOption.WRITE,
                StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS)),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }

    private static void writeAndSync(FileChannel file, byte[] data) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) file.write(buffer);
        file.force(true);
    }

    private static void requireRootOwned(Path path, boolean directory) throws IOException {
        Map<String, Object> attributes;
        try {
            attributes = Files.readAttributes(path, "unix:uid,mode,isDirectory,isRegularFile",
                    LinkOption.NOFOLLOW_LINKS);
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("UpdTab requires Linux file ownership checks", unsupported);
        }
        if ((int) attributes.get("uid") != 0 || ((int) attributes.get("mode") & 0022) != 0
                || !Boolean.TRUE.equals(attributes.get(directory ? "isDirectory" : "isRegularFile"))) {
            throw new IOException("UpdTab path is not protected: " + path);
        }
    }

    private static String sha256(Path file, long limit, BooleanSupplier eligible) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
        try (InputStream stream = new DigestInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), digest)) {
            byte[] block = new byte[65536];
            int count;
            while ((count = stream.read(block)) != -1) {
                LocalDatabaseLock.requireUpgradeEligibility(eligible);
                limit -= count;
                if (limit < 0) throw new IOException("UpdTab file exceeded the expected size");
            }
        }
        LocalDatabaseLock.requireUpgradeEligibility(eligible);
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
        return hex.toString();
    }
}
