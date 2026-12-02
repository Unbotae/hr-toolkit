package com.hrtoolkit.console.features.database.upgrade;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;

/** Runs the bundled implementation while its maintenance owner remains alive. */
public final class OwnedUpdTabRunner {
    static final String CONNECTION_PIPE = "--toolkit-connection-pipe";

    private OwnedUpdTabRunner() { }

    public static void main(String[] args) throws Throwable {
        if (args.length > 0 && CONNECTION_PIPE.equals(args[0])) {
            java.io.DataInputStream pipe = new java.io.DataInputStream(System.in);
            java.util.List<String> parameters = new java.util.ArrayList<>(
                    java.util.Arrays.asList(args).subList(1, args.length));
            for (String key : new String[]{"--jdbc-url", "--username", "--password"}) {
                parameters.add(key);
                parameters.add(pipe.readUTF());
            }
            args = parameters.toArray(new String[0]);
        }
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
