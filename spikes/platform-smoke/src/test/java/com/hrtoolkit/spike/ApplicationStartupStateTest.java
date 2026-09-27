package com.hrtoolkit.spike;

public final class ApplicationStartupStateTest {
    public static void main(String[] args) {
        assertState(
                ApplicationStartupState.Stage.STOPPED,
                ApplicationStartupState.classify(false, false, false, false));
        assertState(
                ApplicationStartupState.Stage.CONTAINER_STARTING,
                ApplicationStartupState.classify(true, false, false, false));
        assertState(
                ApplicationStartupState.Stage.APPLICATION_STARTING,
                ApplicationStartupState.classify(true, true, false, false));
        assertState(
                ApplicationStartupState.Stage.FRONTEND_PENDING,
                ApplicationStartupState.classify(true, true, true, false));
        assertState(
                ApplicationStartupState.Stage.READY,
                ApplicationStartupState.classify(true, true, true, true));

        assertFalse(ApplicationStartupState.probeMatches(200, "", "peccbj"));
        assertFalse(ApplicationStartupState.probeMatches(403, "peccbj", "peccbj"));
        assertFalse(ApplicationStartupState.probeMatches(200, "hcm", "peccbj"));
        assertTrue(ApplicationStartupState.probeMatches(200, " peccbj\n", "peccbj"));

        assertTrue(ApplicationStartupState.probeIndicatesStarted(
                200, "peccbj", "peccbj", "机器码不匹配"));
        assertTrue(ApplicationStartupState.probeIndicatesStarted(
                200, "<html>机器码不匹配，请重新注册</html>", "peccbj", "机器码不匹配"));
        assertFalse(ApplicationStartupState.probeIndicatesStarted(
                200, "Welcome to nginx", "peccbj", "机器码不匹配"));
        assertFalse(ApplicationStartupState.probeIndicatesStarted(
                500, "机器码不匹配", "peccbj", "机器码不匹配"));

        System.out.println("PASS ApplicationStartupStateTest");
    }

    private static void assertState(
            ApplicationStartupState.Stage expected,
            ApplicationStartupState.Stage actual) {
        if (expected != actual) {
            throw new AssertionError("expected " + expected + " but got " + actual);
        }
    }

    private static void assertTrue(boolean value) {
        if (!value) {
            throw new AssertionError("expected true");
        }
    }

    private static void assertFalse(boolean value) {
        if (value) {
            throw new AssertionError("expected false");
        }
    }
}
