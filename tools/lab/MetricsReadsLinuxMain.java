package com.hrtoolkit.console.platform.transport;

import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

/** Explicit offline verification helper, excluded from product compilation. */
public final class MetricsReadsLinuxMain {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !"Linux".equals(System.getProperty("os.name")) || "root".equals(System.getProperty("user.name")))
            throw new IllegalArgumentException("Use the dedicated Linux non-root verification directory");
        List<String> passed = new ArrayList<>();
        for (String name : new String[]{
                "com.hrtoolkit.console.platform.transport.ScopedLogReaderTest",
                "com.hrtoolkit.console.platform.transport.ScopedLogCatalogTest",
                "com.hrtoolkit.console.platform.transport.LinuxAnchoredLogFileTest",
                "com.hrtoolkit.console.platform.transport.NodeMetricsViewTest",
                "com.hrtoolkit.console.features.metrics.ResourceMetricsServiceTest",
                "com.hrtoolkit.console.platform.center.NodeMetricsProjectionTest"}) {
            Class<?> type = Class.forName(name);
            for (Method test : type.getDeclaredMethods()) if (test.isAnnotationPresent(org.junit.jupiter.api.Test.class)) {
                Constructor<?> constructor = type.getDeclaredConstructor(); constructor.setAccessible(true);
                Object instance = constructor.newInstance();
                for (Field field : type.getDeclaredFields()) if (field.isAnnotationPresent(org.junit.jupiter.api.io.TempDir.class)) {
                    field.setAccessible(true); field.set(instance, Files.createTempDirectory(Paths.get(args[0]), "metrics-"));
                }
                test.setAccessible(true);
                try { test.invoke(instance); passed.add(type.getSimpleName()+"."+test.getName()); }
                catch (InvocationTargetException failure) { throw new AssertionError(test.getName(), failure.getCause()); }
            }
        }
        System.out.println("LINUX_METRICS_READS_ACCEPTED " + passed.size() + " " + passed);
    }
}
