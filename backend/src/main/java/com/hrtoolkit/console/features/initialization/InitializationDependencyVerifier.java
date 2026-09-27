package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

public interface InitializationDependencyVerifier {
    void verifyDatabase(ToolkitConfig.Database database);
    void verifyRedis(ToolkitConfig.Redis redis);
}
