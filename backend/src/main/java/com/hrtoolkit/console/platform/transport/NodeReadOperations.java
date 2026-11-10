package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;

@FunctionalInterface
public interface NodeReadOperations {
    JsonNode execute(NodeReadOperation operation, JsonNode arguments) throws Exception;
}
