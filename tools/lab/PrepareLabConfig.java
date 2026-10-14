import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Base64;

public final class PrepareLabConfig {
    public static void main(String[] args) throws Exception {
        ToolkitConfig config = new YamlConfigStore(Paths.get(args[0])).load();
        String password = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Paths.get(args[2]))));
        SecretHasher.HashedSecret secret = new SecretHasher().hash(password);
        config.getInitialization().getSecurity().setSecondaryPasswordSalt(secret.getSalt());
        config.getInitialization().getSecurity().setSecondaryPasswordHash(secret.getHash());
        config.getInitialization().getSecurity().setIterations(secret.getIterations());
        new YamlConfigStore(Paths.get(args[1])).save(config);
        System.out.println("LAB_CONFIG_PREPARED");
    }
}
