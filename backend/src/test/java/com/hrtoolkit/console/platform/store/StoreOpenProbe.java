package com.hrtoolkit.console.platform.store;

import java.nio.file.Paths;
import java.sql.SQLException;

public final class StoreOpenProbe {
    private StoreOpenProbe() { }
    public static void main(String[] args) throws Exception {
        try (ToolkitDatabase ignored = new ToolkitDatabase(Paths.get(args[0]))) {
            throw new AssertionError("Second JVM unexpectedly opened active store");
        } catch (SQLException expected) {
            if (expected.getErrorCode() != 90020) throw expected;
            System.out.println("FILE_LOCK_REJECTED");
        }
    }
}
