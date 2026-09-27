package com.hrtoolkit.spike;

import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class PseudoTerminalSmokeTest {
    private static final String MARKER = "HR_PTY_READY";

    public static void main(String[] args) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String[] command = windows
                ? new String[] {"cmd.exe", "/Q"}
                : new String[] {"/bin/sh", "-i"};

        Map<String, String> environment = new HashMap<String, String>(System.getenv());
        environment.put("TERM", "xterm-256color");

        PtyProcess process = new PtyProcessBuilder(command)
                .setEnvironment(environment)
                .setDirectory(new File(".").getCanonicalPath())
                .setInitialColumns(120)
                .setInitialRows(32)
                .setRedirectErrorStream(true)
                .start();

        try {
            OutputStream input = process.getOutputStream();
            String lineBreak = windows ? "\r\n" : "\n";
            input.write(("echo " + MARKER + lineBreak).getBytes(StandardCharsets.UTF_8));
            input.write(("exit" + lineBreak).getBytes(StandardCharsets.UTF_8));
            input.flush();

            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new AssertionError("PTY child did not exit within 10 seconds");
            }

            String output = readAll(process.getInputStream());
            if (!output.contains(MARKER)) {
                throw new AssertionError("PTY output did not contain marker. Output: " + output);
            }

            System.out.println("PASS PseudoTerminalSmokeTest os=" + System.getProperty("os.name")
                    + " arch=" + System.getProperty("os.arch")
                    + " exit=" + process.exitValue());
        } finally {
            process.destroy();
        }
    }

    private static String readAll(InputStream stream) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = stream.read(buffer)) >= 0) {
            output.write(buffer, 0, read);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }
}
