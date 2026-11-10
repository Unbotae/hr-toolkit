package com.hrtoolkit.console.features.metrics;

import java.util.Collections;
import java.util.List;

/** Local paths used to select a disk and measure configured application logs. */
@FunctionalInterface
public interface ResourceMetricPaths {
    String logDirectory();

    default List<String> deploymentPaths() {
        return Collections.emptyList();
    }
}
