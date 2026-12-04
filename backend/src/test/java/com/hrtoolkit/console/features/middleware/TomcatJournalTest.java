package com.hrtoolkit.console.features.middleware;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TomcatJournalTest {
    @Test void commandRequiresBothTheUniqueBoundUnitAndAnExactTimeWindow() throws Exception {
        Instant start=Instant.ofEpochSecond(100,123000000), end=Instant.ofEpochSecond(205,45000000);
        String unit="hr1-tomcat.service";
        List<String> args=TomcatJournal.arguments(unit,unit,start,end);
        assertTrue(args.contains("--unit="+unit));
        assertTrue(args.contains("--since=@100.123000"));
        assertTrue(args.contains("--until=@205.045000"));
        assertThrows(IOException.class,()->TomcatJournal.arguments(unit,"hr3-tomcat.service",start,end));
        assertThrows(IOException.class,()->TomcatJournal.arguments("*.service","*.service",start,end));
        assertThrows(IOException.class,()->TomcatJournal.arguments(unit,unit,end,start));
    }
}
