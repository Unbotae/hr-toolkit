package com.hrtoolkit.console.features.records;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ExecutionRecordInput {
    final String module, feature, operation, target, executor, result, summary, errorCategory, log;
    final Map<String, String> parameters, targetSnapshot;
    final List<ExecutionStep> timeline;
    final List<String> notificationIds;
    final List<ExecutionArtifact> artifacts;
    final Instant startedAt, finishedAt;

    public ExecutionRecordInput(String module, String feature, String operation, String target, String executor,
                                String result, String summary, String errorCategory,
                                Map<String, String> parameters, Map<String, String> targetSnapshot,
                                List<ExecutionStep> timeline, String log, List<String> notificationIds,
                                List<ExecutionArtifact> artifacts, Instant startedAt, Instant finishedAt) {
        this.module = module; this.feature = feature; this.operation = operation; this.target = target;
        this.executor = executor; this.result = result; this.summary = summary; this.errorCategory = errorCategory;
        this.parameters = parameters; this.targetSnapshot = targetSnapshot; this.timeline = timeline; this.log = log;
        this.notificationIds = notificationIds; this.artifacts = artifacts;
        this.startedAt = startedAt; this.finishedAt = finishedAt;
    }
}
