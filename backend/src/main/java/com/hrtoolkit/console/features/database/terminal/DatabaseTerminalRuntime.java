package com.hrtoolkit.console.features.database.terminal;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.sql.Connection;

public interface DatabaseTerminalRuntime {
    Connection connect(ToolkitConfig.Database database, String username, String password) throws Exception;
}
