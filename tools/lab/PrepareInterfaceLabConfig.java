import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;
import java.io.InputStream;

public final class PrepareInterfaceLabConfig {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        ToolkitConfig config = new YamlConfigStore(Paths.get(args[1])).load();
        ToolkitConfig.Database db = config.getInitialization().getDatabase();
        ToolkitConfig.Redis redis = config.getInitialization().getRedis();
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        List<Map<String,Object>> documents = new ArrayList<Map<String,Object>>();
        try (ZipFile jar = new ZipFile(args[0]); InputStream stream = jar.getInputStream(jar.getEntry("BOOT-INF/classes/application.yml"));
             MappingIterator<Map<String,Object>> iterator = yaml.readerFor(Map.class).readValues(stream)) {
            while (iterator.hasNext()) documents.add(iterator.next());
        }
        ObjectMapper json = new ObjectMapper();
        for (Map<String,Object> document : documents) {
            if (document == null) continue;
            if (document.containsKey("server")) map(document,"server").put("port",19095);
            if (document.containsKey("spring")) {
                Map<String,Object> spring = map(document,"spring");
                if (spring.containsKey("redis")) {
                    Map<String,Object> cached = map(spring,"redis");
                    cached.put("host",redis.getHost()); cached.put("port",redis.getPort());
                    cached.put("password",redis.getPassword()); cached.put("database",redis.getDatabase());
                    String password = redis.getPassword() == null || redis.getPassword().isEmpty()
                            ? "null" : json.writeValueAsString(redis.getPassword());
                    map(cached,"redisson").put("config", "singleServerConfig:\n  address: "
                            + json.writeValueAsString("redis://"+redis.getHost()+":"+redis.getPort())
                            + "\n  password: "+password+"\n  database: "+redis.getDatabase()
                            + "\ncodec: !<org.redisson.codec.JsonJacksonCodec> {}\n");
                }
                for (String key : new String[] {"datasource","second-datasource"}) {
                    if (!spring.containsKey(key)) continue;
                    Map<String,Object> source = map(spring,key);
                    source.put("jdbc-url",db.getUrl()); source.put("username",db.getUsername());
                    source.put("password",db.getPassword()); source.put("driver-class-name","dm.jdbc.driver.DmDriver");
                }
            }
            if (document.containsKey("logging")) map(document,"logging").put("home","/opt/hr3/log_path/api-lab");
            if (document.containsKey("xxl")) map(map(map(document,"xxl"),"job"),"executor").put("port",19096);
            replaceHrAddress(document);
        }
        StringBuilder output = new StringBuilder();
        for (Map<String,Object> document : documents) if (document != null) output.append(yaml.writeValueAsString(document));
        Files.write(Paths.get(args[2]),output.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("Interface lab configuration prepared; port19095, configured HR database and Redis, no public endpoint");
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> map(Map<String,Object> parent,String key) {
        Object existing=parent.get(key);
        if (existing instanceof Map) return (Map<String,Object>)existing;
        Map<String,Object> value=new LinkedHashMap<String,Object>(); parent.put(key,value); return value;
    }
    @SuppressWarnings("unchecked")
    private static void replaceHrAddress(Map<String,Object> map) {
        for (Map.Entry<String,Object> entry : map.entrySet()) {
            if (entry.getKey().equals("baseHrPath") && entry.getValue() instanceof Map)
                ((Map<String,Object>)entry.getValue()).put("Value","http://127.0.0.1:8080");
            else if (entry.getValue() instanceof Map) replaceHrAddress((Map<String,Object>)entry.getValue());
        }
    }
}
