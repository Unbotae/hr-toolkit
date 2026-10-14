import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;

/** Makes a reversible, single-value configuration fault for the isolated HR only. */
public final class PrepareApplicationFault {
    public static void main(String[] args) throws Exception {
        ToolkitConfig config = new YamlConfigStore(Paths.get(args[0])).load();
        String url = config.getInitialization().getDatabase().getUrl();
        String original = new String(Files.readAllBytes(Paths.get(args[1])), StandardCharsets.UTF_8);
        if (!url.startsWith("jdbc:dm://127.0.0.1:5236/") || original.indexOf(url) < 0
                || original.indexOf(url) != original.lastIndexOf(url)) throw new IllegalStateException("Ambiguous lab application URL");
        String invalid = url.replace("127.0.0.1:5236", "127.0.0.1:1");
        Files.write(Paths.get(args[2]), original.replace(url, invalid).getBytes(StandardCharsets.UTF_8));
        System.out.println("ISOLATED_APPLICATION_CONNECTION_FAULT_PREPARED");
    }
}
