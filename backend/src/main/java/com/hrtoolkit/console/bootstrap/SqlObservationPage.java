package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;

/** Keeps each SQL observation page inside the machine message budget. */
final class SqlObservationPage {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PAGE_BYTES = 58 * 1024;
    private static final int PAGE_FIELDS_RESERVE = 256;

    private SqlObservationPage() { }

    static ObjectNode project(Map<String, Object> snapshot, int offset) throws JsonProcessingException {
        if (offset < 0 || offset > 1000) throw new IllegalArgumentException("Invalid observation offset");
        ObjectNode page = JSON.createObjectNode();
        for (String field : new String[] {"running", "database", "username", "failed", "startedAt", "message", "total", "coverage"}) {
            page.set(field, JSON.valueToTree(snapshot.get(field)));
        }
        List<?> source = (List<?>) snapshot.get("rows");
        page.put("offset", offset);
        page.put("matched", source.size());
        ArrayNode rows = page.putArray("rows");
        int remaining = PAGE_BYTES - PAGE_FIELDS_RESERVE - JSON.writeValueAsBytes(page).length;
        if (remaining < 0) throw new IllegalArgumentException("Observation metadata exceeds the page budget");

        int index = offset;
        while (index < source.size()) {
            JsonNode row = JSON.valueToTree(source.get(index));
            int bytes = JSON.writeValueAsBytes(row).length + 1;
            if (bytes > remaining) {
                if (rows.isEmpty()) page.put("oversizeRow", index++);
                break;
            }
            rows.add(row);
            remaining -= bytes;
            index++;
        }
        if (index < source.size()) page.put("nextOffset", index);
        else page.putNull("nextOffset");
        return page;
    }
}
