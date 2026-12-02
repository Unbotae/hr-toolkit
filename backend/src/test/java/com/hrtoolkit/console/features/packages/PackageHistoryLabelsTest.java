package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PackageHistoryLabelsTest {
    @Test
    void aDifferentPackageCannotEraseAFailureAndOnlyOneVerifiedVersionIsCurrent() {
        ObjectMapper json = new ObjectMapper();
        ObjectNode snapshot = json.createObjectNode();
        ArrayNode records = snapshot.putArray("records");
        add(records, "old", "a", "SUCCEEDED", false);
        add(records, "bad", "b", "FAILED", true);
        List<ObjectNode> marked = labels(snapshot);
        assertFalse(marked.stream().anyMatch(r -> r.path("current").asBoolean()));
        add(records, "other", "c", "SUCCEEDED", false);
        marked = labels(snapshot);
        assertTrue(row(marked, "bad").path("unverified").asBoolean());
        assertTrue(row(marked, "other").path("current").asBoolean());
        add(records, "retry", "b", "SUCCEEDED", false);
        marked = labels(snapshot);
        assertFalse(row(marked, "bad").path("unverified").asBoolean());
        assertEquals("FAILED", row(marked, "bad").path("status").asText());
        assertTrue(row(marked, "retry").path("current").asBoolean());
        assertFalse(row(marked, "other").path("current").asBoolean());
        assertEquals(4, marked.size());
    }

    @Test
    void sortsAnExactSecondBeforeItsFractionalSecond() {
        ObjectNode snapshot = new ObjectMapper().createObjectNode();
        ArrayNode records = snapshot.putArray("records");
        add(records, "earlier", "old", "SUCCEEDED", false);
        add(records, "later", "new", "SUCCEEDED", false);
        ((ObjectNode)records.get(0)).put("startedAt", "2026-12-03T00:00:00Z");
        ((ObjectNode)records.get(1)).put("startedAt", "2026-12-03T00:00:00.100Z");
        List<ObjectNode> result = labels(snapshot);
        assertTrue(row(result, "later").path("current").asBoolean());
        assertFalse(row(result, "earlier").path("current").asBoolean());
    }

    private void add(ArrayNode records, String id, String hash, String status, boolean replaced) {
        records.addObject().put("id", id).put("kind", "WAR").put("operation", "UPGRADE").put("sha256", hash).put("packageName",
                "same.war").put("status", status).put("startedAt", "2026-01-0" + records.size()).put("warReplaced", replaced);
    }

    private List<ObjectNode> labels(ObjectNode snapshot) {
        List<ObjectNode> result = new ArrayList<>();
        CenterPackageRoutes.mergeRows(result, snapshot, "node", Collections.emptyMap(), Collections.emptyMap());
        return result;
    }

    private ObjectNode row(List<ObjectNode> result, String id) {
        return result.stream().filter(r -> id.equals(r.path("id").asText())).findFirst().get();
    }

}
