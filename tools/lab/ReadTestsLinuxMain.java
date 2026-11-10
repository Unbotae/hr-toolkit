package com.hrtoolkit.console.platform.transport;

import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

/** Runs the focused filesystem regression methods offline on the actual Linux/JDK8 provider. */
public final class ReadTestsLinuxMain {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || "root".equals(System.getProperty("user.name"))) throw new IllegalArgumentException("Use isolated non-root test directory");
        List<String> passed = new ArrayList<>();
        for (Class<?> type : new Class<?>[]{ScopedLogReaderTest.class, LinuxAnchoredLogFileTest.class}) {
            for (Method test : type.getDeclaredMethods()) if (test.isAnnotationPresent(org.junit.jupiter.api.Test.class)) {
                Object instance = type.getDeclaredConstructor().newInstance();
                Field directory = type.getDeclaredField("directory"); directory.setAccessible(true);
                directory.set(instance, Files.createTempDirectory(Paths.get(args[0]), "regression-"));
                try { test.invoke(instance); passed.add(test.getName()); }
                catch (InvocationTargetException failure) { throw new AssertionError(test.getName(), failure.getCause()); }
            }
        }
        System.out.println("LINUX_FS_TESTS_ACCEPTED " + passed.size() + " " + passed);
    }
}
