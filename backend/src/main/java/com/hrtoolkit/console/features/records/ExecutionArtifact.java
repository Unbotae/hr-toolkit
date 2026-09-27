package com.hrtoolkit.console.features.records;

public final class ExecutionArtifact {
    private String name;
    private String type;
    private String location;
    private long sizeBytes;
    private boolean available;

    public ExecutionArtifact() { }
    public ExecutionArtifact(String name, String type, String location, long sizeBytes, boolean available) {
        this.name = name; this.type = type; this.location = location; this.sizeBytes = sizeBytes; this.available = available;
    }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public String getLocation() { return location; }
    public void setLocation(String location) { this.location = location; }
    public long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(long sizeBytes) { this.sizeBytes = sizeBytes; }
    public boolean isAvailable() { return available; }
    public void setAvailable(boolean available) { this.available = available; }
}
