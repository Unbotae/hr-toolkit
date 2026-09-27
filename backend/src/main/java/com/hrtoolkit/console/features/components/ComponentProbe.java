package com.hrtoolkit.console.features.components;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

public interface ComponentProbe {
    ComponentObservation database(ToolkitConfig.Database database);
    ComponentObservation redis(ToolkitConfig.Redis redis);
    TomcatObservation tomcat(String home);
}
