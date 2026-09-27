package com.hrtoolkit.spike;

import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;

import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class LinuxPseudoTerminalBehaviorTest {
    private static final long OUTPUT_TIMEOUT_MILLIS = 5000L;

    public static void main(String[] args) throws Exception {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            System.out.println("SKIP LinuxPseudoTerminalBehaviorTest on " + System.getProperty("os.name"));
            return;
        }

        String shell = new File("/bin/bash").canExecute() ? "/bin/bash" : "/bin/sh";
        String[] command = shell.endsWith("bash")
                ? new String[] {shell, "--noprofile", "--norc", "-i"}
                : new String[] {shell, "-i"};

        Map<String, String> environment = new HashMap<String, String>(System.getenv());
        environment.put("TERM", "xterm-256color");
        environment.put("LC_ALL", "C.UTF-8");

        PtyProcess process = new PtyProcessBuilder(command)
                .setEnvironment(environment)
                .setDirectory(new File(".").getCanonicalPath())
                .setInitialColumns(120)
                .setInitialRows(32)
                .setRedirectErrorStream(true)
                .start();
        Session session = new Session(process);

        try {
            session.send("printf '__READY__\\n'\n");
            session.await("__READY__", OUTPUT_TIMEOUT_MILLIS);
            session.send("stty -echo\n");
            Thread.sleep(200L);

            session.send("printf '__SIZE1__'; stty size; printf '__SIZE1_END__\\n'\n");
            String initialSize = session.await("__SIZE1_END__", OUTPUT_TIMEOUT_MILLIS);
            assertBetween(initialSize, "__SIZE1__", "__SIZE1_END__", "32 120");

            process.setWinSize(new WinSize(100, 40));
            Thread.sleep(150L);
            session.send("printf '__SIZE2__'; stty size; printf '__SIZE2_END__\\n'\n");
            String resized = session.await("__SIZE2_END__", OUTPUT_TIMEOUT_MILLIS);
            assertBetween(resized, "__SIZE2__", "__SIZE2_END__", "40 100");

            session.send("printf '__UTF8__中文终端测试__UTF8_END__\\n'\n");
            session.await("__UTF8__中文终端测试__UTF8_END__", OUTPUT_TIMEOUT_MILLIS);

            session.send("sleep 30\n");
            Thread.sleep(500L);
            long interruptStarted = System.nanoTime();
            session.sendByte(3);
            Thread.sleep(150L);
            session.send("printf '__CTRL_C_OK__\\n'\n");
            session.await("__CTRL_C_OK__", OUTPUT_TIMEOUT_MILLIS);
            long interruptMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interruptStarted);
            if (interruptMillis >= OUTPUT_TIMEOUT_MILLIS) {
                throw new AssertionError("Ctrl+C did not interrupt the foreground command promptly");
            }

            session.send("if command -v vi >/dev/null 2>&1; then printf '__EDITOR_PRESENT__\\n'; else printf '__EDITOR_MISSING__\\n'; fi\n");
            String editorProbe = session.awaitEither(
                    "__EDITOR_PRESENT__", "__EDITOR_MISSING__", OUTPUT_TIMEOUT_MILLIS);
            boolean editorPresent = editorProbe.contains("__EDITOR_PRESENT__");
            if (editorPresent) {
                session.send("rm -f vi-smoke.txt\n");
                session.send("vi vi-smoke.txt\n");
                Thread.sleep(800L);
                session.send("iPTY_VI_OK");
                session.sendByte(27);
                session.send(":wq\r");
                Thread.sleep(800L);
                session.send("printf '__VI_CONTENT__'; cat vi-smoke.txt; printf '__VI_END__\\n'; rm -f vi-smoke.txt\n");
                String editorOutput = session.await("__VI_END__", OUTPUT_TIMEOUT_MILLIS);
                assertBetween(editorOutput, "__VI_CONTENT__", "__VI_END__", "PTY_VI_OK");
            }

            session.send("exit\n");
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                throw new AssertionError("PTY shell did not exit within five seconds");
            }

            System.out.println("PASS LinuxPseudoTerminalBehaviorTest shell=" + shell
                    + " ctrlCMillis=" + interruptMillis
                    + " editor=" + (editorPresent ? "vi" : "not-installed"));
        } finally {
            process.destroy();
            session.join();
        }
    }

    private static void assertBetween(String output, String start, String end, String expected) {
        String normalized = output.replace("\r", "").replace("\n", " ").replaceAll("\\s+", " ");
        int startIndex = normalized.lastIndexOf(start);
        int endIndex = normalized.indexOf(end, startIndex + start.length());
        if (startIndex < 0 || endIndex < 0) {
            throw new AssertionError("Missing output markers: " + start + " / " + end);
        }
        String actual = normalized.substring(startIndex + start.length(), endIndex).trim();
        if (!actual.contains(expected)) {
            throw new AssertionError("Expected '" + expected + "' between markers, got '" + actual + "'");
        }
    }

    private static final class Session {
        private final PtyProcess process;
        private final OutputStream input;
        private final StringBuilder output = new StringBuilder();
        private final Thread reader;

        private Session(PtyProcess process) throws Exception {
            this.process = process;
            this.input = process.getOutputStream();
            this.reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    readOutput();
                }
            }, "pty-smoke-reader");
            this.reader.setDaemon(true);
            this.reader.start();
        }

        private void send(String value) throws Exception {
            input.write(value.getBytes(StandardCharsets.UTF_8));
            input.flush();
        }

        private void sendByte(int value) throws Exception {
            input.write(value);
            input.flush();
        }

        private String await(String marker, long timeoutMillis) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (System.nanoTime() < deadline) {
                synchronized (output) {
                    if (output.indexOf(marker) >= 0) {
                        return output.toString();
                    }
                }
                if (!process.isAlive()) {
                    break;
                }
                Thread.sleep(25L);
            }
            throw new AssertionError("Timed out waiting for " + marker + ". Output: " + snapshot());
        }

        private String awaitEither(String first, String second, long timeoutMillis) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (System.nanoTime() < deadline) {
                synchronized (output) {
                    if (output.indexOf(first) >= 0 || output.indexOf(second) >= 0) {
                        return output.toString();
                    }
                }
                if (!process.isAlive()) {
                    break;
                }
                Thread.sleep(25L);
            }
            throw new AssertionError("Timed out waiting for either marker. Output: " + snapshot());
        }

        private String snapshot() {
            synchronized (output) {
                return output.toString();
            }
        }

        private void join() throws InterruptedException {
            reader.join(1000L);
        }

        private void readOutput() {
            try {
                Reader stream = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8);
                char[] buffer = new char[2048];
                int read;
                while ((read = stream.read(buffer)) >= 0) {
                    synchronized (output) {
                        output.append(buffer, 0, read);
                    }
                }
            } catch (Exception error) {
                synchronized (output) {
                    output.append("\n__READER_ERROR__").append(error.toString());
                }
            }
        }
    }
}
