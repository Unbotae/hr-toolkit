package com.hrtoolkit.console.features.terminal;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.io.IOException;
import java.util.Arrays;

/** Standalone, opt-in Linux probe; never connects to the application API. */
public final class LinuxPtyLoginProbe {
    private LinuxPtyLoginProbe() { }

    public static void main(String[] args) throws Exception {
        Path parent = args.length == 0 ? Paths.get(System.getProperty("java.io.tmpdir")) : Paths.get(args[0]);
        Path work = Files.createTempDirectory(parent.toRealPath(), "hr-toolkit-pty-probe-");
        Resources resources = new Resources(work);
        Thread hook = new Thread(() -> {
            try { resources.close(); } catch (Exception failure) { System.err.println("PROBE shutdown cleanup failed: " + failure); }
        }, "pty-probe-cleanup");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            LinuxLoginShellResolver.Launch launch = new LinuxLoginShellResolver().resolve(System.getenv(), work);
            System.out.println("PROBE work=" + work + " command=" + Arrays.toString(launch.command));
            System.out.println("PROBE home=" + launch.environment.get("HOME") + " user=" + launch.environment.get("USER"));
            String name = Paths.get(launch.command[0]).getFileName().toString();
            if ("csh".equals(name) || "tcsh".equals(name) || "fish".equals(name)) {
                throw new IllegalStateException("UNSUPPORTED: POSIX command probe selected " + name + "; not a compatibility pass");
            }
            TerminalProcess process = new PtyTerminalProcessFactory(work).open(100, 30);
            resources.process = process;
            Transcript transcript = new Transcript(process.output());
            resources.transcript = transcript;
            Thread reader = new Thread(transcript, "pty-probe-reader");
            resources.reader = reader;
            reader.setDaemon(true);
            reader.start();
            // Keep history and editor state in this probe's own directory, not the real home.
            send(process, "cd " + quote(work) + "; HISTFILE=" + quote(work.resolve(".shell_history")) + "; export HISTFILE; "
                    + "printf '\\n%s%s|%s|%s|%s|%s|%s\\n' '__TK_' 'IDENTITY__' \"$0\" \"$-\" \"$HOME\" \"$SHELL\" \"$$\"; "
                    + "test -t 0 && test -t 1 && printf '%s%s\\n' '__TK_' 'TTY__'; "
                    + "printf '%s%s:%s\\n' '__TK_' 'UNICODE__' '\u4e2d\u6587'; "
                    + "if command -v vi >/dev/null 2>&1; then printf '%s%s:present\\n' '__TK_' 'VI__'; "
                    + "else printf '%s%s:absent\\n' '__TK_' 'VI__'; fi; "
                    + "if [ -n \"${BASH_VERSION-}\" ]; then shopt -q login_shell && printf '%s%s\\n' '__TK_' 'LOGIN__'; fi\n");
            transcript.await("__TK_TTY__", 10_000);
            transcript.await("__TK_UNICODE__:\u4e2d\u6587", 10_000);
            if ("bash".equals(name)) transcript.await("__TK_LOGIN__", 10_000);
            String identity = transcript.line("__TK_IDENTITY__|", 10_000);
            String[] parts = identity.split("\\|", -1);
            if (parts.length != 6 || !parts[2].contains("i") || !parts[5].matches("[0-9]+"))
                throw new IllegalStateException("Not interactive or incomplete identity: " + identity);
            String commandLine = new String(Files.readAllBytes(Paths.get("/proc", parts[5], "cmdline")), StandardCharsets.UTF_8);
            if (!Arrays.asList(commandLine.split("\\x00")).contains("-l") && !commandLine.startsWith("-"))
                throw new IllegalStateException("Actual shell has no login invocation: " + commandLine.replace('\0', ' '));
            System.out.println(identity);
            System.out.println("PROBE actualShell=" + commandLine.replace('\0', ' '));
            String vi = transcript.line("__TK_VI__:", 10_000);
            process.resize(132, 43);
            send(process, "printf '\\n%s%s:' '__TK_' 'SIZE__'; stty size\n");
            if (!"__TK_SIZE__:43 132".equals(transcript.line("__TK_SIZE__:", 10_000)))
                throw new IllegalStateException("PTY resize was not observed by stty");
            System.out.println("PASS resize rows=43 columns=132");

            send(process, "printf '\\n%s%s\\n' '__TK_' 'SLEEP__'; sleep 30; printf '\\n%s%s\\n' '__TK_' 'SLEEP_FINISHED__'\n");
            transcript.await("__TK_SLEEP__", 10_000);
            Thread.sleep(300);
            process.input().write(3);
            process.input().flush();
            Thread.sleep(200);
            send(process, "printf '\\n%s%s\\n' '__TK_' 'AFTER_INTERRUPT__'\n");
            transcript.await("__TK_AFTER_INTERRUPT__", 5_000);
            if (transcript.text().contains("__TK_SLEEP_FINISHED__")) throw new IllegalStateException("sleep was not interrupted");
            System.out.println("PASS interactive/login invocation, tty, Unicode and Ctrl+C");
            if ("__TK_VI__:absent".equals(vi)) {
                System.out.println("SKIP VI_EDIT: vi is not installed/available in this user's login PATH");
            } else if ("__TK_VI__:present".equals(vi)) {
                editWithVi(process, transcript, work);
            } else {
                throw new IllegalStateException("Unknown vi discovery result: " + vi);
            }
        } finally {
            try { resources.close(); }
            finally { Runtime.getRuntime().removeShutdownHook(hook); }
        }
        System.out.println("PASS PROBE_COMPLETE (check any explicit VI_EDIT skip above)");
    }

    private static void editWithVi(TerminalProcess process, Transcript transcript, Path work) throws Exception {
        Path file = work.resolve("probe.txt");
        Path ready = work.resolve("vi-ready");
        Path editorHome = Files.createDirectory(work.resolve("vi-home"));
        Files.write(file, "before\n".getBytes(StandardCharsets.UTF_8));
        String editorEnvironment = "HOME=" + quote(editorHome) + " XDG_CONFIG_HOME=" + quote(editorHome)
                + " XDG_STATE_HOME=" + quote(editorHome) + " XDG_CACHE_HOME=" + quote(editorHome)
                + " VIMINIT= EXINIT= ";
        String readyName = ready.toString().replace("\\", "\\\\").replace(" ", "\\ ").replace("|", "\\|");
        send(process, editorEnvironment + "command vi -c " + quote("w " + readyName) + " " + quote(file)
                + "; result=$?; printf '\\n%s%s:%s\\n' '__TK_' 'VI_EXIT__' \"$result\"\n");
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (!Files.isRegularFile(ready)) {
            if (System.nanoTime() >= deadline) throw new IllegalStateException("vi did not complete its initial :w command");
            if (transcript.text().contains("__TK_VI_EXIT__:")) throw new IllegalStateException("vi exited before becoming ready");
            Thread.sleep(50);
        }
        // vi -c has entered the editor before this file exists. ESC also dismisses startup messages.
        send(process, "\u001b1G0iPTY vi \u4e2d\u6587\r\u001b:wq\r");
        String exit = transcript.line("__TK_VI_EXIT__:", 15_000);
        if (!"__TK_VI_EXIT__:0".equals(exit)) throw new IllegalStateException("vi failed: " + exit);
        String actual = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        if (!"PTY vi \u4e2d\u6587\nbefore\n".equals(actual))
            throw new IllegalStateException("vi persisted unexpected text: " + actual);
        System.out.println("PASS VI_EDIT: real vi insert/save/quit; exact UTF-8 text including Chinese verified");
    }

    private static String quote(Path path) { return quote(path.toString()); }
    private static String quote(String text) { return "'" + text.replace("'", "'\"'\"'") + "'"; }

    private static final class Resources {
        final Path work;
        TerminalProcess process;
        Thread reader;
        Transcript transcript;
        boolean closed;
        Resources(Path work) { this.work = work; }
        synchronized void close() throws Exception {
            if (closed) return;
            Exception failure = null;
            try {
                if (process != null) process.close();
                if (reader != null) reader.join(2000);
                if (transcript != null) System.out.println("PROBE transcript:\n" + transcript.text());
                if (process != null && process.isAlive()) throw new IllegalStateException("Probe shell survived close");
                if (reader != null && reader.isAlive()) throw new IllegalStateException("Probe output reader survived close");
            } catch (Exception error) {
                failure = error;
            }
            try {
                // walkFileTree does not follow symlinks; only this createTempDirectory result is removed.
                if (Files.exists(work, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.walkFileTree(work, new SimpleFileVisitor<Path>() {
                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                        Files.delete(file); return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                        if (error != null) throw error;
                        Files.delete(directory); return FileVisitResult.CONTINUE;
                    }
                });
            } catch (Exception cleanupError) {
                if (failure == null) failure = cleanupError;
                else failure.addSuppressed(cleanupError);
            }
            if (failure != null) throw failure;
            closed = true;
            System.out.println("PASS CLEANUP: shell closed; own temp files removed=" + !Files.exists(work));
        }
    }

    private static void send(TerminalProcess process, String command) throws Exception {
        process.input().write(command.getBytes(StandardCharsets.UTF_8));
        process.input().flush();
    }

    private static final class Transcript implements Runnable {
        private final InputStream input;
        private final java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        Transcript(InputStream input) { this.input = input; }
        @Override public void run() {
            byte[] buffer = new byte[2048];
            try {
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    synchronized (this) {
                        if (output.size() + count > 1_048_576) throw new IllegalStateException("Probe output exceeded limit");
                        output.write(buffer, 0, count);
                        notifyAll();
                    }
                }
            } catch (Exception ignored) { }
        }
        synchronized String text() { return new String(output.toByteArray(), StandardCharsets.UTF_8); }
        synchronized void await(String marker, long timeout) throws Exception {
            long deadline = System.nanoTime() + timeout * 1_000_000L;
            while (!text().contains(marker)) {
                if (System.nanoTime() >= deadline) throw new IllegalStateException("Timed out: " + marker + "\n" + text());
                wait(50);
            }
        }
        synchronized String line(String marker, long timeout) throws Exception {
            await(marker, timeout);
            long deadline = System.nanoTime() + timeout * 1_000_000L;
            while (true) {
                String text = text();
                int start = text.indexOf(marker);
                int end = text.indexOf('\n', start);
                if (end >= 0) return text.substring(start, end).trim();
                if (System.nanoTime() >= deadline) throw new IllegalStateException("Incomplete probe output");
                wait(50);
            }
        }
    }
}
