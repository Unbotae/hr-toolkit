package com.hrtoolkit.console.features.database.debug;

import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;

import java.time.Instant;
import java.util.Collections;

public final class SqlDebugActionHistory {
    private SqlDebugActionHistory() {
    }

    public static void record(ExecutionRecordService records, String database, String operator,
                              String action, String outcome, String message) {
        Instant now = Instant.now();
        records.record(new ExecutionRecordInput("DATABASE_DEBUG", "SQL调试", action, database, operator,
                outcome, message, null, Collections.emptyMap(), Collections.emptyMap(),
                Collections.emptyList(), "", Collections.emptyList(), Collections.emptyList(), now, now));
    }
}
