package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

class ApplicationLogIdentityTest {
    @TempDir Path temp;

    private InitializationService service(String name) throws Exception {
        Path logs = Files.createDirectories(temp.resolve("logs"));
        Path yml = temp.resolve("application.yml");
        Files.write(yml, ("spring.datasource.url: jdbc:dm://127.0.0.1:9/HR\nlogging.home: '" + logs + "'\n"
                + (name == null ? "" : "logging.name: '" + name + "'\n")).getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = ToolkitConfig.defaults();
        InitializationService service = new InitializationService(config, new YamlConfigStore(temp.resolve("toolkit.yml")),
                temp.resolve("work"), new ApplicationConfigDetector());
        service.bindApplication("HR", "OTHER", "DM", false, yml);
        return service;
    }
    private void status(InitializationView view, String expected) {
        assertThat(view.getModules()).filteredOn(module -> "LOGS".equals(module.getKey())).singleElement().satisfies(module -> {
            assertThat(module.getStatus()).isEqualTo(expected);
        });
    }
    private void file(String relative) throws Exception {
        Path target = temp.resolve("logs").resolve(relative); Files.createDirectories(target.getParent());
        Files.write(target, new byte[0]);
    }
    @Test void acceptsStandardCategoryFoldersWithoutRequiringLogFiles() throws Exception {
        InitializationService service = service(null);
        status(service.verifyModule("LOGS", null), "FAILED");
        Files.createDirectories(temp.resolve("logs/error")); Files.createDirectories(temp.resolve("logs/info"));
        status(service.verifyModule("LOGS", null), "PASSED");
    }
    @Test void acceptsCategoryFoldersWhenNameCannotBeResolvedAndFilesAreNamedDifferently() throws Exception {
        InitializationService service = service("${UNKNOWN_LOG_NAME}"); file("error/longshine.log");
        status(service.verifyModule("LOGS", null), "PASSED");
    }
    @Test void rejectsUnrelatedTextWrongPrefixAndFakeArchiveNames() throws Exception {
        InitializationService service = service("longshine");
        for (String name : new String[]{"readme.txt", "other.error.log", "longshine.error.log.bak", "longshine.error.2026-99-99.0.log"}) file(name);
        status(service.verifyModule("LOGS", null), "FAILED");
    }
    @Test void acceptsReadableCurrentLogEvenEmptyAndReportsEvidence() throws Exception {
        InitializationService service = service("longshine"); file("error/longshine.error.log");
        InitializationView view = service.verifyModule("LOGS", null); status(view, "PASSED");
        assertThat(view.getModules()).anySatisfy(m -> {assertThat(m.getKey()).isEqualTo("LOGS");
            assertThat(m.getMessage()).contains("日志分类目录", "error");});
    }
    @Test void acceptsOnlyHistoricalLogsWithoutRequiringRecentModification() throws Exception {
        InitializationService service = service(null); file("info/longshine.info.2020-08-27.5.log");
        status(service.verifyModule("LOGS", null), "PASSED");
    }
    @Test void honorsConfiguredPrefixIncludingLiteralRegexCharacters() throws Exception {
        InitializationService service = service("hr+app"); file("longshine.error.log"); file("hrapp.error.log");
        status(service.verifyModule("LOGS", null), "FAILED"); file("hr+app.api.log");
        status(service.verifyModule("LOGS", null), "PASSED");
    }
    @Test void doesNotSearchArbitraryDeepSubdirectories() throws Exception {
        InitializationService service = service(null); file("backup/old/longshine.error.log");
        status(service.verifyModule("LOGS", null), "FAILED");
    }
    @Test void manualPathFailureDoesNotReplaceSavedPathOrLeaveModuleEnabled() throws Exception {
        InitializationService service = service(null); file("longshine.error.log");
        status(service.verifyModule("LOGS", null), "PASSED");
        InitializationPaths paths = new InitializationPaths(); paths.setApplicationLogDirectory(Files.createDirectory(temp.resolve("unrelated")).toString());
        InitializationModuleRequest request = new InitializationModuleRequest(); request.setPaths(paths);
        InitializationView result = service.verifyModule("LOGS", request); status(result, "FAILED");
        assertThat(result.getApplicationConfig().getLogDirectory()).isEqualTo(temp.resolve("logs").toString());
    }
    @Test void rejectsDirectoriesDisguisedAsLogFiles() throws Exception {
        InitializationService service = service(null); Files.createDirectory(temp.resolve("logs/longshine.error.log"));
        status(service.verifyModule("LOGS", null), "FAILED");
    }
    @Test void unresolvedConfiguredNameDoesNotSilentlyUseStandardName() throws Exception {
        InitializationService service = service("${UNKNOWN_LOG_NAME}"); file("longshine.error.log");
        status(service.verifyModule("LOGS", null), "FAILED");
    }
}
