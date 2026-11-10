package com.hrtoolkit.console.platform.center;

import java.util.List;
import java.util.Objects;

/** Trusted center inventory, not browser-provided node names or runtime discovery. */
public interface CenterNodeDirectory {
    List<Node> listNodes();

    final class Node {
        private final String id;
        private final String name;
        public Node(String id, String name) {
            this.id = Objects.requireNonNull(id, "id");
            this.name = Objects.requireNonNull(name, "name");
            if (id.trim().isEmpty() || !id.equals(id.trim())) throw new IllegalArgumentException("Invalid node id");
        }
        public String getId() { return id; }
        public String getName() { return name; }
    }
}
