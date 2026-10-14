import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

public final class MetricRetentionFixture {
    private static final String MARKER = "hr-toolkit-owned-retention-fixture-20261015\n";
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !"appuser".equals(System.getProperty("user.name")))
            throw new IllegalArgumentException("Run as auxiliary appuser with prepare or clean");
        Path root = Paths.get("/home/appuser/hr-toolkit-aux/work/metrics");
        if (!Files.isDirectory(root) || !root.equals(root.toRealPath())) throw new IllegalStateException("Unexpected metrics root");
        Path[] files = { root.resolve("metrics-2001-02-03.jsonl"),
                root.resolve("metrics-retention-acceptance-keep.jsonl"),
                root.resolve("logs/log-usage-2001-02-03.json"),
                root.resolve("logs/log-usage-retention-acceptance-keep.json") };
        for (Path file : files) {
            if ("prepare".equals(args[0])) {
                Files.createDirectories(file.getParent());
                Files.write(file, MARKER.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
            } else if ("clean".equals(args[0])) {
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                            || !new String(Files.readAllBytes(file), StandardCharsets.UTF_8).equals(MARKER))
                        throw new IllegalStateException("Fixture identity changed; refusing cleanup");
                    Files.delete(file);
                }
            } else throw new IllegalArgumentException("Use prepare or clean");
        }
        System.out.println("AUXILIARY_METRIC_RETENTION_FIXTURE_" + args[0].toUpperCase());
    }
}
