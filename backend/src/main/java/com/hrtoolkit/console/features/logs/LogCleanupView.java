package com.hrtoolkit.console.features.logs;

import java.util.Collections;
import java.util.List;

public final class LogCleanupView {
    private final LogCleanupRule application;
    private final LogCleanupRule tomcat;
    private final String applicationRoot;
    private final String tomcatRoot;
    private final String applicationNextRun;
    private final String tomcatNextRun;
    private final List<LogCleanupRun> recentRuns;

    public LogCleanupView(LogCleanupRule application, LogCleanupRule tomcat, String applicationRoot,
                          String tomcatRoot, String applicationNextRun, String tomcatNextRun,
                          List<LogCleanupRun> recentRuns) {
        this.application = application;
        this.tomcat = tomcat;
        this.applicationRoot = applicationRoot;
        this.tomcatRoot = tomcatRoot;
        this.applicationNextRun = applicationNextRun;
        this.tomcatNextRun = tomcatNextRun;
        this.recentRuns = Collections.unmodifiableList(recentRuns);
    }

    public LogCleanupRule getApplication() { return application; }
    public LogCleanupRule getTomcat() { return tomcat; }
    public String getApplicationRoot() { return applicationRoot; }
    public String getTomcatRoot() { return tomcatRoot; }
    public String getApplicationNextRun() { return applicationNextRun; }
    public String getTomcatNextRun() { return tomcatNextRun; }
    public List<LogCleanupRun> getRecentRuns() { return recentRuns; }
}
