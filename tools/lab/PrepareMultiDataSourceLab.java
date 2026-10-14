import org.yaml.snakeyaml.Yaml;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

public final class PrepareMultiDataSourceLab {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !"/home/appuser/aux-mysql-application-private.yml".equals(args[0]))
            throw new IllegalArgumentException("Dedicated auxiliary fixture only");
        Map<String, Object> original = new Yaml().load(new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8));
        Map<String, Object> multiple = new LinkedHashMap<String, Object>(original);
        String url = String.valueOf(multiple.remove("spring.datasource.url"));
        Object username = multiple.remove("spring.datasource.username");
        Object password = multiple.remove("spring.datasource.password");
        for (String key : new String[]{"main", "other"}) {
            String prefix = "spring.datasource.dynamic.datasource." + key;
            multiple.put(prefix + ".url", key.equals("main") ? url : url.replace("/hr_toolkit_acceptance?", "/hr_toolkit_unrelated?"));
            multiple.put(prefix + ".username", username);
            multiple.put(prefix + ".password", password);
        }
        String base = "/home/appuser/aux-multisource-application";
        byte[] bytes = new Yaml().dump(multiple).getBytes(StandardCharsets.UTF_8);
        Files.write(Paths.get(base + "-private.yml"), bytes);
        Files.write(Paths.get(base + "-saved-private.yml"), bytes);
        multiple.put("spring.datasource.dynamic.datasource.main.url", url.replace(":3306/", ":1/"));
        Files.write(Paths.get(base + "-changed-private.yml"), new Yaml().dump(multiple).getBytes(StandardCharsets.UTF_8));
        System.out.println("MULTISOURCE_PRIVATE_FIXTURES_PREPARED");
    }
}
