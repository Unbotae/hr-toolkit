import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;
import java.util.List;

/** Isolated QEMU/JVM reproducer; not part of the product. */
public final class DigestStressProbe {
    public static void main(String[] args) throws Exception {
        final Path file = Paths.get(args[0]);
        final int rounds = Integer.parseInt(args[1]);
        final int workers = Integer.parseInt(args[2]);
        final byte[] expected = digest(file);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<Void>> results = new ArrayList<Future<Void>>();
            for (int w = 0; w < workers; w++) {
                results.add(pool.submit(new Callable<Void>() {
                    public Void call() throws Exception {
                        for (int n = 0; n < rounds; n++) {
                            if (!Arrays.equals(expected, digest(file))) {
                                throw new AssertionError("Digest mismatch " + n);
                            }
                            System.out.println("DIGEST_OK " + Thread.currentThread().getName() + " " + n);
                        }
                        return null;
                    }
                }));
            }
            for (Future<Void> result : results) result.get();
        } finally {
            pool.shutdownNow();
        }
        System.out.println("ALL_DIGESTS_PASSED");
    }

    private static byte[] digest(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        try (InputStream input = Files.newInputStream(file)) {
            for (int n; (n = input.read(buffer)) >= 0;) digest.update(buffer, 0, n);
        }
        return digest.digest();
    }
}
