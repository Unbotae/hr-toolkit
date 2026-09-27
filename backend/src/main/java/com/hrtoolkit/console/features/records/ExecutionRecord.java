package com.hrtoolkit.console.features.records;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ExecutionRecord {
    private String id;
    private String startedAt;
    private String finishedAt;
    private String module;
    private String feature;
    private String operation;
    private String target;
    private String executor;
    private String result;
    private long durationMillis;
    private String summary;
    private String errorCategory;
    private Map<String, String> parameters = new LinkedHashMap<String, String>();
    private Map<String, String> targetSnapshot = new LinkedHashMap<String, String>();
    private List<ExecutionStep> timeline = new ArrayList<ExecutionStep>();
    private List<String> relatedNotificationIds = new ArrayList<String>();
    private List<ExecutionArtifact> artifacts = new ArrayList<ExecutionArtifact>();
    private boolean logAvailable;
    private long logBytes;

    public ExecutionRecord() { }
    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getStartedAt() { return startedAt; }
    public void setStartedAt(String startedAt) { this.startedAt = startedAt; }
    public String getFinishedAt() { return finishedAt; }
    public void setFinishedAt(String finishedAt) { this.finishedAt = finishedAt; }
    public String getModule() { return module; }
    public void setModule(String module) { this.module = module; }
    public String getFeature() { return feature; }
    public void setFeature(String feature) { this.feature = feature; }
    public String getOperation() { return operation; }
    public void setOperation(String operation) { this.operation = operation; }
    public String getTarget() { return target; }
    public void setTarget(String target) { this.target = target; }
    public String getExecutor() { return executor; }
    public void setExecutor(String executor) { this.executor = executor; }
    public String getResult() { return result; }
    public void setResult(String result) { this.result = result; }
    public long getDurationMillis() { return durationMillis; }
    public void setDurationMillis(long durationMillis) { this.durationMillis = durationMillis; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public String getErrorCategory() { return errorCategory; }
    public void setErrorCategory(String errorCategory) { this.errorCategory = errorCategory; }
    public Map<String, String> getParameters() { return parameters; }
    public void setParameters(Map<String, String> parameters) { this.parameters = parameters; }
    public Map<String, String> getTargetSnapshot() { return targetSnapshot; }
    public void setTargetSnapshot(Map<String, String> targetSnapshot) { this.targetSnapshot = targetSnapshot; }
    public List<ExecutionStep> getTimeline() { return timeline; }
    public void setTimeline(List<ExecutionStep> timeline) { this.timeline = timeline; }
    public List<String> getRelatedNotificationIds() { return relatedNotificationIds; }
    public void setRelatedNotificationIds(List<String> relatedNotificationIds) { this.relatedNotificationIds = relatedNotificationIds; }
    public List<ExecutionArtifact> getArtifacts() { return artifacts; }
    public void setArtifacts(List<ExecutionArtifact> artifacts) { this.artifacts = artifacts; }
    public boolean isLogAvailable() { return logAvailable; }
    public void setLogAvailable(boolean logAvailable) { this.logAvailable = logAvailable; }
    public long getLogBytes() { return logBytes; }
    public void setLogBytes(long logBytes) { this.logBytes = logBytes; }
}
