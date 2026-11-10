import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.transport.ScopedLogReader;
import java.nio.file.*;
import java.util.Collections;

/** Failure-injection entrypoint for the Linux verification bundle only. */
public final class NativeUnavailableLinuxCheck {
    public static void main(String[] args) throws Exception {
        try (ScopedLogReader reader = new ScopedLogReader(Collections.singletonMap("app", Paths.get(args[0])))) {
            JsonNode result = reader.list();
            if (result.path("roots").get(0).path("available").asBoolean()) throw new AssertionError("Log native capability should be unavailable");
            System.out.println("NATIVE_UNAVAILABLE_DEGRADES_WITHOUT_NODE_FAILURE");
        }
    }
}
