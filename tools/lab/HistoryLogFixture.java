import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Base64;

/** Parent-run preparation only. Creates one new child of the existing AUX application log root. */
public final class HistoryLogFixture {
    private static final String DAY = "2099-10-15";

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3) throw new IllegalArgumentException("Use: HistoryLogFixture <existing-log-root> <run-id> [stop-MiB=32]");
        if (!"appuser".equals(System.getProperty("user.name"))
                || !System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux")) {
            throw new IllegalArgumentException("Prepare this fixture as appuser on the auxiliary Linux guest");
        }
        String id = args[1];
        if (!id.matches("[a-z][a-z0-9_]{5,32}")) throw new IllegalArgumentException("Use a fresh lower-case run ID of 6..33 characters");
        int stopMiB = args.length == 3 ? Integer.parseInt(args[2]) : 32;
        if (stopMiB < 8 || stopMiB > 256) throw new IllegalArgumentException("Stop fixture must be 8..256 MiB");
        Path logRoot = Paths.get(args[0]);
        if (!logRoot.isAbsolute() || !logRoot.normalize().equals(logRoot)
                || !logRoot.startsWith(Paths.get("/home/appuser"))
                || !Files.isDirectory(logRoot, LinkOption.NOFOLLOW_LINKS)
                || !logRoot.toRealPath().equals(logRoot)) throw new IllegalArgumentException("Use the existing real appuser log root");
        Path root = logRoot.resolve("hr_history_" + id);
        Files.createDirectory(root); // Never reuse, overwrite, or recursively clean an earlier fixture.
        String main = "hmain_" + id, exact = "hexact_" + id, other = "hother_" + id, stop = "hstop_" + id;
        write(root, "longshine." + main + ".log", DAY + " 23:59:59 INFO EmployeeId current-only");
        write(root, archive(main, LocalDate.parse(DAY).minusDays(1).toString(), 0), DAY + " 00:00:00 ERROR EmployeeId previous-date");
        write(root, archive(main, LocalDate.parse(DAY).plusDays(1).toString(), 0), DAY + " 00:00:00 ERROR EmployeeId next-date");
        write(root, archive(main, DAY, 2),
                DAY + " 10:00:00 INFO begin-2 \u5f00\u5934\u4e2d\u6587",
                DAY + " 10:00:01 ERROR EmployeeId missing \u4eba\u4e8b\u4e2d\u6587",
                DAY + " 10:00:02 INFO after-2",
                DAY + " 10:05:00 ERROR employeeId duplicate \u4e2d\u6587",
                DAY + " 10:05:01 INFO after-duplicate",
                DAY + " 10:10:00 INFO final-2");
        write(root, archive(main, DAY, 10),
                DAY + " 11:00:00 INFO begin-10",
                DAY + " 11:00:01 ERROR EmployeeId missing \u4eba\u4e8b\u4e2d\u6587",
                DAY + " 11:00:02 INFO after-10");
        write(root, archive(exact, DAY, 2), "needle", "Needle", "prefix needle suffix", "  needle  ");
        write(root, archive(other, DAY, 2), DAY + " 10:00:01 ERROR EmployeeId other-type");
        byte[] row = new byte[128]; Arrays.fill(row, (byte) ' ');
        byte[] prefix = (DAY + " 12:00:00 INFO NO_MATCH " + id).getBytes(StandardCharsets.UTF_8);
        System.arraycopy(prefix, 0, row, 0, prefix.length); row[row.length - 1] = '\n';
        byte[] block = new byte[8192];
        for (int at = 0; at < block.length; at += row.length) System.arraycopy(row, 0, block, at, row.length);
        try (OutputStream output = Files.newOutputStream(root.resolve(archive(stop, DAY, 2)), StandardOpenOption.CREATE_NEW)) {
            for (long remaining = stopMiB * 1024L * 1024L; remaining > 0; remaining -= block.length) output.write(block);
        }
        // All interpolated JSON strings are restricted ASCII or Base64, without an external JSON dependency.
        String encodedRoot = Base64.getEncoder().encodeToString(root.toString().getBytes(StandardCharsets.UTF_8));
        String manifest = "{\"version\":1,\"runId\":\"" + id + "\",\"date\":\"" + DAY
                + "\",\"owner\":\"appuser\",\"rootBase64\":\"" + encodedRoot + "\",\"stopMiB\":" + stopMiB + "}\n";
        Files.write(root.resolve("fixture.json"), manifest.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
        System.out.println("HISTORY_FIXTURE_READY " + root);
    }

    private static String archive(String type, String date, int segment) {
        return "longshine." + type + '.' + date + '.' + segment + ".log";
    }

    private static void write(Path root, String name, String... lines) throws Exception {
        Files.write(root.resolve(name), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
    }
}
