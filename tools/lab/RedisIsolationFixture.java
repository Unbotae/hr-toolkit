import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.features.middleware.LinuxMiddlewareRuntime;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;

/** Reads only the disposable lab configuration and writes known test keys. */
public final class RedisIsolationFixture {
    private static final String KEY = "hr-toolkit:acceptance:20261015";
    public static void main(String[] args) throws Exception {
        ToolkitConfig.Redis config = new YamlConfigStore(Paths.get("/opt/hr3/toolkit-appuser.yml"))
                .load().getInitialization().getRedis();
        int target = config.getDatabase(), other = (target + 1) % 16;
        try (Socket socket = new Socket(config.getHost(), config.getPort())) {
            socket.setSoTimeout(5000);
            InputStream input = new BufferedInputStream(socket.getInputStream());
            OutputStream output = new BufferedOutputStream(socket.getOutputStream());
            if (config.getPassword() != null && !config.getPassword().isEmpty()) command(input, output, "AUTH", config.getPassword());
            if (args[0].equals("cross-node-listen")) {
                command(input, output, "CONFIG", "SET", "bind", "127.0.0.1 ::1 10.0.2.15");
                System.out.println("LAB_REDIS_CROSS_NODE_LISTENER_READY");
            } else if (args[0].equals("restore-listen")) {
                command(input, output, "CONFIG", "SET", "bind", "127.0.0.1 ::1");
                System.out.println("LAB_REDIS_LOOPBACK_LISTENER_RESTORED");
            } else if (args[0].equals("prepare")) {
                command(input, output, "SELECT", String.valueOf(target)); command(input, output, "SET", KEY, "target");
                command(input, output, "SELECT", String.valueOf(other)); command(input, output, "SET", KEY, "unrelated");
                System.out.println("REDIS_SENTINELS_PREPARED target=" + target + " other=" + other);
            } else {
                command(input, output, "SELECT", String.valueOf(target));
                if (command(input, output, "GET", KEY) != null) throw new AssertionError("Target cache was not cleared");
                command(input, output, "SELECT", String.valueOf(other));
                if (!"unrelated".equals(command(input, output, "GET", KEY))) throw new AssertionError("Other database was affected");
                command(input, output, "DEL", KEY);
                config.setPassword("deliberately-wrong-lab-password");
                if (!"UNREACHABLE".equals(new LinuxMiddlewareRuntime(Paths.get("/opt/hr3/toolkit-work"))
                        .redisStatus(config).getStatus())) throw new AssertionError("Wrong password was accepted");
                System.out.println("REDIS_TARGET_ONLY_AND_AUTH_FAILURE_PASSED");
            }
        }
    }
    private static String command(InputStream in, OutputStream out, String... args) throws Exception {
        out.write(("*" + args.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (String value : args) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            out.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(bytes); out.write('\r'); out.write('\n');
        }
        out.flush();
        String header = line(in); char kind = header.charAt(0);
        if (kind == '-') throw new IllegalStateException("Redis fixture command failed");
        if (kind != '$') return header.substring(1);
        int size = Integer.parseInt(header.substring(1)); if (size < 0) return null;
        byte[] data = new byte[size]; int offset = 0;
        while (offset < size) { int n = in.read(data, offset, size - offset); if (n < 0) throw new IllegalStateException("EOF"); offset += n; }
        line(in); return new String(data, StandardCharsets.UTF_8);
    }
    private static String line(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int n; (n = in.read()) != -1;) {
            if (n == '\n') return new String(out.toByteArray(), StandardCharsets.UTF_8).replace("\r", "");
            out.write(n);
        }
        throw new IllegalStateException("EOF");
    }
}
