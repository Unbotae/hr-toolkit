package com.hrtoolkit.console.features.terminal;

import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TerminalServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void consumesOneTimeTicketsAndRecordsTheShellSession() throws Exception {
        FakeProcess process = new FakeProcess("appuser@host:~$ ");
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("records")));
        TerminalService service = new TerminalService((columns, rows) -> process, records,
                Executors.newSingleThreadScheduledExecutor(), Instant::now, 600_000L);
        try {
            TerminalTicket ticket = service.issueTicket("admin");
            TerminalService.Session session = service.open(ticket.getTicket(), 120, 32);
            session.write("free -h\r".getBytes(StandardCharsets.UTF_8));
            session.resize(140, 40);
            session.close("DISCONNECTED");

            assertThat(new String(process.input.toByteArray(), StandardCharsets.UTF_8)).isEqualTo("free -h\r");
            assertThat(process.columns).isEqualTo(140);
            assertThat(process.rows).isEqualTo(40);
            assertThat(records.query(new com.hrtoolkit.console.features.records.ExecutionRecordFilter(
                    null, null, null, null, null, null, null, 1, 50))
                    .getRecords()).singleElement().satisfies(record -> {
                        assertThat(record.getOperation()).isEqualTo("Shell 会话");
                        assertThat(record.getExecutor()).isEqualTo("admin");
                        assertThat(record.getResult()).isEqualTo("INTERRUPTED");
                    });
            assertThatThrownBy(() -> service.open(ticket.getTicket(), 120, 32))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("票据");
        } finally { service.close(); }
    }

    private static final class FakeProcess implements TerminalProcess {
        private final ByteArrayOutputStream input = new ByteArrayOutputStream();
        private final ByteArrayInputStream output;
        private int columns; private int rows; private boolean alive = true;
        private FakeProcess(String output) { this.output = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)); }
        @Override public java.io.InputStream output() { return output; }
        @Override public java.io.OutputStream input() { return input; }
        @Override public void resize(int columns, int rows) { this.columns = columns; this.rows = rows; }
        @Override public boolean isAlive() { return alive; }
        @Override public void close() { alive = false; }
    }
}
