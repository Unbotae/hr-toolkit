import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;

public final class PrepareScheduledLogFixtures {
    public static void main(String[] args) throws Exception {
        Path root = Paths.get("/home/appuser/hr-toolkit-aux/scheduled-log-acceptance");
        Path app = Files.createDirectories(root.resolve("application/error"));
        Path home = Files.createDirectories(root.resolve("tomcat"));
        for (String name : new String[]{"bin", "logs", "work", "temp", "webapps/longshine"})
            Files.createDirectories(home.resolve(name));
        for (String script : new String[]{"startup.sh", "shutdown.sh"}) {
            Path file = home.resolve("bin/" + script);
            Files.write(file, "#!/bin/sh\nexit 0\n".getBytes(StandardCharsets.UTF_8));
            if (!file.toFile().setExecutable(true, true)) throw new IllegalStateException("Cannot set fixture executable");
        }
        for (Path file : new Path[]{app.resolve("longshine.error.2001-01-01.0.log"),
                app.resolve("longshine.error.log"), home.resolve("logs/catalina.2001-01-01.log"),
                home.resolve("logs/catalina.out"), root.resolve("outside-preserved.log")}) {
            if (!Files.exists(file)) Files.write(file, "scheduled-test-preserve-current\n".getBytes(StandardCharsets.UTF_8));
        }
        Path link = app.resolve("linked.2001-01-01.log");
        if (!Files.exists(link)) Files.createSymbolicLink(link, root.resolve("outside-preserved.log"));
        System.out.println("AUXILIARY_SCHEDULED_LOG_FIXTURES_PREPARED");
    }
}
