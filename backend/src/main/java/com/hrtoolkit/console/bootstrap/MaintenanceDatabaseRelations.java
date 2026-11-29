package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.database.relations.DatabaseRelationsQuery;
import com.hrtoolkit.console.features.database.relations.DatabaseRelationsService;
import com.hrtoolkit.console.features.database.terminal.EmbeddedDatabaseTerminalRuntime;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.util.Map;

final class MaintenanceDatabaseRelations implements AutoCloseable {
    private final YamlConfigStore store;
    private final ToolkitConfig binding = new ToolkitConfig();
    private final DatabaseRelationsService relations;
    private volatile boolean closed;

    MaintenanceDatabaseRelations(YamlConfigStore store, EmbeddedDatabaseTerminalRuntime runtime) {
        this.store = store;
        relations = new DatabaseRelationsService(binding, runtime);
    }

    Map<String, Object> inspect(DatabaseRelationsQuery query) throws IOException {
        ToolkitConfig saved = verifiedConfiguration();
        binding.setInitialization(saved.getInitialization());
        Map<String, Object> result = query.inspect(relations, () -> !closed);
        if (closed || !relations.matchesBinding(verifiedConfiguration())) {
            throw new IllegalArgumentException("数据库绑定已变化或关系服务已关闭，请重新查询");
        }
        return result;
    }

    private ToolkitConfig verifiedConfiguration() throws IOException {
        ToolkitConfig current = store.load();
        if (!"READY".equals(current.getInitializationState()) || !current.getInitialization().isDatabaseVerified()
                || current.getInitialization().isRevalidationPending()) {
            throw new IllegalArgumentException("数据库绑定已变化或尚未验证，请重新验证数据库连接");
        }
        return current;
    }

    void stopAccepting() {
        closed = true;
    }

    @Override public void close() {
        stopAccepting();
        // Driver close is best-effort during child exit, just like an interrupted read.
        Thread cleanup = new Thread(relations::close, "hr-toolkit-relations-close");
        cleanup.setDaemon(true);
        cleanup.start();
    }
}
