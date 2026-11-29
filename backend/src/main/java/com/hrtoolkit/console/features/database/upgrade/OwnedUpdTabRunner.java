package com.hrtoolkit.console.features.database.upgrade;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;

/** Runs the bundled implementation while its maintenance owner remains alive. */
public final class OwnedUpdTabRunner {
    private OwnedUpdTabRunner() { }

    public static void main(String[] args) throws Throwable {
        watchOwner(System.in, () -> Runtime.getRuntime().halt(125));
        try {
            Class.forName("com.longshine.updtab.UpdTabRunner").getMethod("main", String[].class)
                    .invoke(null, (Object) args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    static void watchOwner(InputStream input, Runnable lost) {
        Thread watcher = new Thread(() -> {
            try {
                while (input.read() != -1) { /* Parent holds the empty pipe until exit. */ }
            } catch (IOException closed) {
                // Loss of the ownership pipe also revokes execution.
            }
            lost.run();
        }, "hr-toolkit-database-upgrade-owner");
        watcher.setDaemon(true);
        watcher.start();
    }
}
