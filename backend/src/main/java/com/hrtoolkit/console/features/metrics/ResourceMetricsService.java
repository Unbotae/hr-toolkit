package com.hrtoolkit.console.features.metrics;

import com.hrtoolkit.console.features.host.HostProbe;
import com.hrtoolkit.console.features.host.HostSnapshot;
import com.hrtoolkit.console.features.notifications.ResourceAlertObservation;
import com.hrtoolkit.console.features.notifications.ResourceAlertObserver;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

public final class ResourceMetricsService implements AutoCloseable {
    private final ResourceCollector collector;
    private final MetricHistoryRepository history;
    private final LogUsageHistoryRepository logHistory;
    private final HostProbe hostProbe;
    private final ToolkitConfig config;
    private final Supplier<Instant> clock;
    private final ResourceAlertObserver alertObserver;
    private final Supplier<ResourceMetricsView.LogUsage> localLogUsage;
    private volatile ResourceSample current;
    private volatile HostSnapshot host;
    private volatile String diskError;
    private volatile ResourceMetricsView.LogUsage logUsage = new ResourceMetricsView.LogUsage(null, null, "应用日志目录尚未统计");
    private volatile String historyError;
    private ScheduledExecutorService scheduler;

    public ResourceMetricsService(ResourceCollector collector, MetricHistoryRepository history,
                                  HostProbe hostProbe, ToolkitConfig config, Supplier<Instant> clock) {
        this(collector, history, null, hostProbe, config, clock, ResourceAlertObserver.NONE);
    }

    public ResourceMetricsService(ResourceCollector collector, MetricHistoryRepository history,
                                  LogUsageHistoryRepository logHistory, HostProbe hostProbe,
                                  ToolkitConfig config, Supplier<Instant> clock) {
        this(collector, history, logHistory, hostProbe, config, clock, ResourceAlertObserver.NONE);
    }

    public ResourceMetricsService(ResourceCollector collector, MetricHistoryRepository history,
                                  LogUsageHistoryRepository logHistory, HostProbe hostProbe,
                                  ToolkitConfig config, Supplier<Instant> clock,
                                  ResourceAlertObserver alertObserver) {
        this(collector, history, logHistory, hostProbe, config, clock, alertObserver, null);
    }

    public ResourceMetricsService(ResourceCollector collector, MetricHistoryRepository history,
                                  LogUsageHistoryRepository logHistory, HostProbe hostProbe,
                                  ToolkitConfig config, Supplier<Instant> clock,
                                  ResourceAlertObserver alertObserver,
                                  Supplier<ResourceMetricsView.LogUsage> localLogUsage) {
        this.collector = collector;
        this.history = history;
        this.logHistory = logHistory;
        this.hostProbe = hostProbe;
        this.config = config;
        this.clock = clock;
        this.alertObserver = alertObserver == null ? ResourceAlertObserver.NONE : alertObserver;
        this.localLogUsage = localLogUsage;
    }

    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newScheduledThreadPool(2, new DaemonThreadFactory());
        refresh();
        scheduler.scheduleAtFixedRate(this::refreshSafely, 5L, 5L, TimeUnit.SECONDS);
        scheduler.scheduleAtFixedRate(this::refreshHostSafely, 60L, 60L, TimeUnit.SECONDS);
        scheduler.execute(this::refreshLogUsageSafely);
        scheduler.scheduleAtFixedRate(this::refreshLogUsageSafely, 24L, 24L, TimeUnit.HOURS);
    }

    public synchronized void refresh() {
        sampleResource();
        refreshHost();
    }

    synchronized void sampleResource() {
        ResourceSample sample = collector.collect();
        current = sample;
        try {
            history.append(sample);
            history.cleanup(sample.getTimestamp());
            historyError = null;
        } catch (IOException exception) {
            historyError = "资源历史写入失败";
        }
        publishAlerts();
    }

    public void refreshLogUsage() {
        if (localLogUsage != null) {
            try {
                ResourceMetricsView.LogUsage measured = localLogUsage.get();
                if (measured == null || measured.getSampledAt() == null || measured.getSampledAt() < 0
                        || (measured.getBytes() == null && (measured.getError() == null || measured.getError().trim().isEmpty()))
                        || (measured.getBytes() != null && (measured.getBytes() < 0 || measured.getError() != null)))
                    throw new IllegalStateException("Invalid local log measurement");
                logUsage = measured;
                if (measured.getBytes() != null) saveLogUsage(measured.getSampledAt(), measured.getBytes());
            } catch (RuntimeException failure) {
                logUsage = new ResourceMetricsView.LogUsage(null, clock.get().toEpochMilli(), "限定日志目录统计失败");
            }
            // A supplied scope is authoritative: never fall back to unrestricted path traversal.
            return;
        }
        String configured = config.getInitialization().getLogDirectory();
        if (configured == null || configured.trim().isEmpty()) {
            logUsage = new ResourceMetricsView.LogUsage(null, clock.get().toEpochMilli(), "应用日志目录未配置");
            return;
        }
        Path directory;
        try {
            directory = Paths.get(configured).toAbsolutePath().normalize();
        } catch (RuntimeException exception) {
            logUsage = new ResourceMetricsView.LogUsage(null, clock.get().toEpochMilli(), "应用日志目录无效");
            return;
        }
        if (!Files.isDirectory(directory) || !Files.isReadable(directory)) {
            logUsage = new ResourceMetricsView.LogUsage(null, clock.get().toEpochMilli(), "应用日志目录当前不可读");
            return;
        }
        long total = 0L;
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                try {
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        total += Files.size(path);
                    }
                } catch (IOException ignored) {
                    // One rotated file disappearing during the scan must not fail the whole directory.
                }
            }
            long sampledAt = clock.get().toEpochMilli();
            logUsage = new ResourceMetricsView.LogUsage(total, sampledAt, null);
            saveLogUsage(sampledAt, total);
        } catch (IOException exception) {
            logUsage = new ResourceMetricsView.LogUsage(null, clock.get().toEpochMilli(), "应用日志目录统计失败");
        }
    }

    private void saveLogUsage(long sampledAt, long total) {
        if (logHistory != null) {
            try { logHistory.save(sampledAt, total); logHistory.cleanup(sampledAt); }
            catch (IOException ignored) { /* Keep a successful current measurement when persistence fails. */ }
        }
    }

    public ResourceMetricsView view(MetricRange range) {
        long end = clock.get().toEpochMilli();
        long start = end - range.getDurationMillis();
        List<ResourceSample> samples = Collections.emptyList();
        String readError = historyError;
        try {
            samples = history.query(start, end, range.getBucketMillis());
        } catch (IOException exception) {
            readError = "资源历史读取失败";
        }
        ResourceSample latest = current;
        if (latest == null && !samples.isEmpty()) {
            latest = samples.get(samples.size() - 1);
        }
        if (latest == null) {
            latest = new ResourceSample(end, null, null, null, null,
                    "CPU 尚无采样", "内存尚无采样");
        }
        List<ResourceMetricsView.Point> cpu = new ArrayList<ResourceMetricsView.Point>();
        List<ResourceMetricsView.Point> memory = new ArrayList<ResourceMetricsView.Point>();
        for (ResourceSample sample : samples) {
            if (sample.getCpuPercent() != null) {
                cpu.add(new ResourceMetricsView.Point(sample.getTimestamp(), sample.getCpuPercent()));
            }
            if (sample.getMemoryPercent() != null) {
                memory.add(new ResourceMetricsView.Point(sample.getTimestamp(), sample.getMemoryPercent()));
            }
        }
        List<ResourceMetricsView.Disk> disks = disks();
        List<ResourceMetricsView.Point> logs = logSeries();
        return new ResourceMetricsView(range.getValue(), start, end, range.getGapThresholdMillis(),
                host == null ? Runtime.getRuntime().availableProcessors() : host.getCpuCores(),
                latest, cpu, memory, disks, selectDisk(disks), diskError, logUsage, logs, readError);
    }

    private List<ResourceMetricsView.Point> logSeries() {
        if (logHistory == null) {
            return Collections.emptyList();
        }
        List<ResourceMetricsView.Point> result = new ArrayList<ResourceMetricsView.Point>();
        try {
            for (LogUsageHistoryRepository.Entry entry : logHistory.query()) {
                result.add(new ResourceMetricsView.Point(entry.getTimestamp(), entry.getBytes()));
            }
        } catch (IOException exception) {
            // Current log usage remains useful even when historical snapshots cannot be read.
        }
        return result;
    }

    private void refreshHost() {
        try {
            host = hostProbe.probe();
            diskError = null;
        } catch (Exception exception) {
            host = null;
            diskError = "磁盘数据读取失败";
        }
        publishAlerts();
    }

    private void publishAlerts() {
        ResourceSample latest = current;
        Double memory = latest == null ? null : latest.getMemoryPercent();
        Double cpuAverage = null;
        long end = clock.get().toEpochMilli();
        try {
            List<ResourceSample> recent = history.query(end - 60_000L, end, 0L);
            double total = 0.0d;
            int count = 0;
            for (ResourceSample sample : recent) {
                if (sample.getCpuPercent() != null) {
                    total += sample.getCpuPercent();
                    count++;
                }
            }
            if (count > 0) cpuAverage = Math.round(total * 10.0d / count) / 10.0d;
        } catch (IOException ignored) {
            // Current memory and disk observations remain useful when history is unavailable.
        }
        List<ResourceAlertObservation.Disk> observedDisks = new ArrayList<ResourceAlertObservation.Disk>();
        for (ResourceMetricsView.Disk disk : disks()) {
            observedDisks.add(new ResourceAlertObservation.Disk(disk.getId(), disk.getDevice(),
                    disk.getMountPoint(), disk.getUsedPercent()));
        }
        alertObserver.observe(new ResourceAlertObservation(cpuAverage, memory, observedDisks));
    }

    private List<ResourceMetricsView.Disk> disks() {
        if (host == null) {
            return Collections.emptyList();
        }
        List<ResourceMetricsView.Disk> disks = new ArrayList<ResourceMetricsView.Disk>();
        for (HostSnapshot.Disk disk : host.getDisks()) {
            disks.add(new ResourceMetricsView.Disk(disk.getDevice(), disk.getMountPoint(),
                    disk.getTotalBytes(), disk.getUsableBytes()));
        }
        Collections.sort(disks, Comparator.comparing(ResourceMetricsView.Disk::getMountPoint));
        return disks;
    }

    private String selectDisk(List<ResourceMetricsView.Disk> disks) {
        if (disks.isEmpty()) {
            return null;
        }
        ToolkitConfig.Initialization app = config.getInitialization();
        for (String candidate : new String[]{app.getPaths().getTomcatHome(), app.getPaths().getFrontendDirectory(),
                app.getApplicationConfigPath()}) {
            try {
                if (candidate == null || candidate.trim().isEmpty()) continue;
                Path path = Paths.get(candidate);
                if (!path.isAbsolute()) continue;
                ResourceMetricsView.Disk deployment = containingDisk(disks, path.toRealPath());
                if (deployment != null) return deployment.getId();
            } catch (IOException | RuntimeException ignored) {
                // Unknown deployment paths retain the previous log-mount/default behavior.
            }
        }
        String configured = config.getInitialization().getLogDirectory();
        ResourceMetricsView.Disk selected = null;
        if (configured != null && !configured.trim().isEmpty()) {
            try {
                Path logPath = Paths.get(configured).toAbsolutePath().normalize();
                selected = containingDisk(disks, logPath);
            } catch (RuntimeException ignored) {
                // Fall back to the first real file system.
            }
        }
        return (selected == null ? disks.get(0) : selected).getId();
    }

    private ResourceMetricsView.Disk containingDisk(List<ResourceMetricsView.Disk> disks, Path path) {
        ResourceMetricsView.Disk selected = null;
        int deepest = -1;
        for (ResourceMetricsView.Disk disk : disks) {
            try {
                Path mount = Paths.get(disk.getMountPoint()).toAbsolutePath().normalize();
                if (path.startsWith(mount) && mount.getNameCount() > deepest) {
                    selected = disk;
                    deepest = mount.getNameCount();
                }
            } catch (RuntimeException ignored) { }
        }
        return selected;
    }

    private void refreshSafely() {
        try {
            sampleResource();
        } catch (RuntimeException ignored) {
            // The next scheduled sample can recover without stopping the scheduler.
        }
    }

    private void refreshLogUsageSafely() {
        try {
            refreshLogUsage();
        } catch (RuntimeException ignored) {
            logUsage = new ResourceMetricsView.LogUsage(null, clock.get().toEpochMilli(), "应用日志目录统计失败");
        }
    }

    private void refreshHostSafely() {
        try {
            refreshHost();
        } catch (RuntimeException ignored) {
            // A later disk refresh can recover without stopping resource sampling.
        }
    }

    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    private static final class DaemonThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "hr-metrics-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
