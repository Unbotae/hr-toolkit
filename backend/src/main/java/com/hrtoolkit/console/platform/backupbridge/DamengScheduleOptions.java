package com.hrtoolkit.console.platform.backupbridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Arrays;
import java.util.Iterator;

/** The only Dameng options a remote schedule may persist. */
public final class DamengScheduleOptions {
    private DamengScheduleOptions() { }

    public static ObjectNode normalize(JsonNode raw) {
        if (raw == null || !raw.isObject() || !raw.path("compress").isBoolean() || !raw.path("lowLoad").isBoolean()) {
            throw invalid();
        }
        Iterator<String> fields = raw.fieldNames();
        while (fields.hasNext()) {
            if (!Arrays.asList("compress", "lowLoad", "fileVersion", "compressionLevel").contains(fields.next())) throw invalid();
        }
        boolean compress = raw.path("compress").booleanValue();
        ObjectNode result = JsonNodeFactory.instance.objectNode()
                .put("compress", compress).put("lowLoad", raw.path("lowLoad").booleanValue());
        if (raw.has("fileVersion")) result.put("fileVersion", integer(raw.get("fileVersion"), 1, Integer.MAX_VALUE));
        if (raw.has("compressionLevel")) {
            if (!compress) throw invalid();
            result.put("compressionLevel", integer(raw.get("compressionLevel"), 0, 9));
        }
        return result;
    }

    private static int integer(JsonNode value, int min, int max) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min || value.intValue() > max) {
            throw invalid();
        }
        return value.intValue();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Dameng schedule options");
    }
}
