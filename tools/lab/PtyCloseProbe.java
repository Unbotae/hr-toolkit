import com.hrtoolkit.console.features.terminal.PtyTerminalProcessFactory;
import com.hrtoolkit.console.features.terminal.TerminalProcess;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.nio.file.Path;

public final class PtyCloseProbe {
    public static void main(String[] args) throws Exception {
        once(args[0]);
        long before = descriptors();
        for (int n = 0; n < (args.length > 1 ? Integer.parseInt(args[1]) : 0); n++) once(args[0]);
        long after = descriptors();
        System.out.println("PTY_DESCRIPTORS before=" + before + " after=" + after);
        if (after > before + 4) throw new AssertionError("PTY descriptors accumulate after close");
    }
    private static long descriptors() throws Exception {
        try (java.util.stream.Stream<Path> files = Files.list(Paths.get("/proc/self/fd"))) { return files.count(); }
    }
    private static void once(String directory) throws Exception {
        TerminalProcess shell = new PtyTerminalProcessFactory(Paths.get(directory)).open(100, 30);
        shell.input().write("trap '' TERM; echo READY\n".getBytes("UTF-8"));
        shell.input().flush();
        StringBuilder output = new StringBuilder();
        while (output.indexOf("READY\r\n") < 0) output.append((char) shell.output().read());
        shell.close();
        if (shell.isAlive()) throw new AssertionError("PTY shell survived close()");
        System.out.println("PASS PTY process is gone after close");
    }
}
