package com.hrtoolkit.console.features.database.upgrade;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public interface UpdTabRuntime {
    Inspection inspect(Path file) throws Exception;
    RunResult run(RunRequest request, LineListener listener) throws Exception;

    interface LineListener { void onLine(String line); }

    final class Inspection {
        private final List<ScriptGroup> groups;
        public Inspection(List<ScriptGroup> groups) { this.groups = groups == null ? new ArrayList<ScriptGroup>() : groups; }
        public List<ScriptGroup> getGroups() { return groups; }
        public int totalScripts() { int total = 0; for (ScriptGroup group : groups) total += group.getCount(); return total; }
        public String minDate() {
            String value = null; for (ScriptGroup group : groups) if (group.getMinDate() != null
                    && (value == null || group.getMinDate().compareTo(value) < 0)) value = group.getMinDate(); return value;
        }
        public String maxDate() {
            String value = null; for (ScriptGroup group : groups) if (group.getMaxDate() != null
                    && (value == null || group.getMaxDate().compareTo(value) > 0)) value = group.getMaxDate(); return value;
        }
    }

    final class ScriptGroup {
        private final String type, minDate, maxDate;
        private final int count;
        public ScriptGroup(String type, int count, String minDate, String maxDate) {
            this.type = type; this.count = count; this.minDate = minDate; this.maxDate = maxDate;
        }
        public String getType() { return type; }
        public int getCount() { return count; }
        public String getMinDate() { return minDate; }
        public String getMaxDate() { return maxDate; }
    }

    final class RunRequest {
        private final Path updTabFile, jobDirectory;
        private final ToolkitConfig.Database database;
        private final String databaseType, begin, end;
        private final boolean dryRun;
        public RunRequest(Path updTabFile, Path jobDirectory, ToolkitConfig.Database database,
                          String databaseType, String begin, String end, boolean dryRun) {
            this.updTabFile = updTabFile; this.jobDirectory = jobDirectory; this.database = database;
            this.databaseType = databaseType; this.begin = begin; this.end = end; this.dryRun = dryRun;
        }
        public Path getUpdTabFile() { return updTabFile; }
        public Path getJobDirectory() { return jobDirectory; }
        public ToolkitConfig.Database getDatabase() { return database; }
        public String getDatabaseType() { return databaseType; }
        public String getBegin() { return begin; }
        public String getEnd() { return end; }
        public boolean isDryRun() { return dryRun; }
    }

    final class RunResult {
        private final int exitCode;
        private final Path failureLog;
        public RunResult(int exitCode, Path failureLog) { this.exitCode = exitCode; this.failureLog = failureLog; }
        public int getExitCode() { return exitCode; }
        public Path getFailureLog() { return failureLog; }
    }
}
