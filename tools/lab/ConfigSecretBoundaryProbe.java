import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Scanner;

public final class ConfigSecretBoundaryProbe {
    public static void main(String[] args) throws Exception {
        String secret = new Scanner(System.in, "UTF-8").useDelimiter("\\A").next().trim();
        if (secret.isEmpty() || args.length != 1) throw new IllegalArgumentException("Expected isolated config and stdin secret");
        Map<?, ?> config = new ObjectMapper(new YAMLFactory()).readValue(Paths.get(args[0]).toFile(), Map.class);
        Map<?, ?> backup = (Map<?, ?>) config.get("databaseBackup");
        if (!"/opt/dmdbms/bin/dimp".equals(backup.get("dimpPath"))) throw new IllegalStateException("Native dimp was not persisted");
        check(config, "", secret);
        System.out.println("PASS NATIVE_CONFIG_OS_SECRET_ABSENT_OUTSIDE_ALLOWED_APPLICATION_CREDENTIALS");
    }

    private static void check(Object value, String path, String secret) {
        if (value instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet())
                check(entry.getValue(), path.isEmpty() ? entry.getKey().toString() : path + "." + entry.getKey(), secret);
        } else if (secret.equals(value) && !"initialization.database.password".equals(path)
                && !"initialization.redis.password".equals(path)) {
            throw new IllegalStateException("Operating-system secret was persisted in " + path);
        }
    }
}
