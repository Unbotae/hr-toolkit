import java.nio.file.Paths;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

public final class LogFixtures {
    private static final Path LIVE=Paths.get("/home/appuser/hr-toolkit-stream-20261015.log");
    public static void main(String[] args) throws Exception {
        String action=args[0];
        if (action.equals("prepare")) {
            write("/opt/hr3/log_path/error/longshine.error.2000-01-01.9876.log", lines("old",30));
            write("/opt/hr3/log_path/error/longshine.error.2099-01-01.9876.log", lines("future",30));
            write("/opt/hr3/log_path/druid/hr-toolkit-acceptance-current.log", lines("current",3));
            Files.setLastModifiedTime(Paths.get("/opt/hr3/log_path/druid/hr-toolkit-acceptance-current.log"),FileTime.from(Instant.parse("2000-01-01T00:00:00Z")));
            write("/opt/apache-tomcat-9.0.31/logs/catalina.2000-01-01.log",lines("tomcat-old",3));
            Files.write(LIVE,lines("initial",30).getBytes(StandardCharsets.UTF_8));
        } else if (action.equals("append")) {
            Files.write(LIVE,lines("appended",2).getBytes(StandardCharsets.UTF_8),StandardOpenOption.APPEND);
        } else if (action.equals("rotate")) {
            Files.move(LIVE,LIVE.resolveSibling("hr-toolkit-stream-20261015.rotated.log"),StandardCopyOption.REPLACE_EXISTING);
            Files.write(LIVE,lines("new-file",100).getBytes(StandardCharsets.UTF_8));
        } else if (action.equals("truncate")) {
            Files.write(LIVE,lines("truncated",1).getBytes(StandardCharsets.UTF_8));
        } else if (action.equals("large")) {
            StringBuilder text=new StringBuilder("AB");
            for(int n=0;n<200000;n++) text.append("中文");
            text.append('\n');
            Files.write(LIVE,text.toString().getBytes(StandardCharsets.UTF_8));
        } else throw new IllegalArgumentException("Unknown fixture action");
        System.out.println("LOG_FIXTURE_"+action.toUpperCase());
    }
    private static void write(String value,String content) throws Exception {
        Path path=Paths.get(value);
        if (!Files.exists(path)) Files.write(path,content.getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW);
    }
    private static String lines(String tag,int count) {
        StringBuilder result=new StringBuilder();
        for(int n=0;n<count;n++) result.append(String.format("2026-10-14 18:00:%02d INFO HR_TOOLKIT_LOG_FIXTURE %s line-%d 目标中文%n",n%60,tag,n));
        return result.toString();
    }
}
