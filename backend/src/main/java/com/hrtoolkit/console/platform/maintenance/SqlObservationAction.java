package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Fixed SQL observation actions. The only text input is a local result filter. */
public enum SqlObservationAction {
    START, SNAPSHOT, CONTINUE, STOP;

    public ObjectNode arguments(JsonNode value) {
        if (value != null && value.isObject()) {
            if (this == CONTINUE) {
                JsonNode offset = value.path("offset");
                if (value.size() == 2 && offset.isIntegralNumber() && offset.canConvertToInt()
                        && offset.intValue() >= 1 && offset.intValue() <= 1000) {
                    String id = MaintenanceDispatch.canonicalUuid(value.path("snapshotId").textValue(), "snapshot ID");
                    return JsonNodeFactory.instance.objectNode().put("snapshotId", id).put("offset", offset.intValue());
                }
            } else if (value.isEmpty()) {
                return JsonNodeFactory.instance.objectNode();
            } else if (this == SNAPSHOT && value.size() == 1) {
                String query = value.path("query").textValue();
                if (query != null && query.length() <= 256 && query.chars().noneMatch(Character::isISOControl)) {
                    return JsonNodeFactory.instance.objectNode().put("query", query);
                }
            }
        }
        throw new IllegalArgumentException("Invalid SQL observation arguments");
    }
}
