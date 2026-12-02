package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;

class ApplicationBackupPlanTest {
    @TempDir Path work;

    @Test void nodeInitializationRoutesVerifyBackupAndRepeatUnderSettings() {
        assertThat(com.hrtoolkit.console.platform.transport.NodeRoutePolicy.allows("POST","/api/init/modules/BACKUP/verify")).isTrue();
        assertThat(com.hrtoolkit.console.platform.transport.NodeRoutePolicy.isMaintenance("POST","/api/settings/initialization/modules/BACKUP/verify")).isTrue();
    }

    @Test void initializationVerifierExitsOnRejectedHostFingerprintAndSettingsRequireUnlock() throws Exception {
        ToolkitConfig node = new ToolkitConfig();
        node.getInitialization().setDatabaseVerified(true);
        node.getInitialization().setDatabaseType("DM");
        Path filename=work.resolve("node.vault");
        YamlConfigStore store=new YamlConfigStore(filename);
        store.save(node);
        com.hrtoolkit.console.platform.auth.Session actor=com.hrtoolkit.console.platform.auth.Session.nodeOperator("fixture","fixture-token");
        try (NodeMaintenance maintenance=new NodeMaintenance(node,store,filename,work,System::nanoTime)) {
            byte[] input="{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertThatThrownBy(() -> maintenance.verifyInitializationBackup(actor,"window","missing",false,input))
                    .hasMessageContaining("指纹");
            try (RuntimeInstanceLock released=RuntimeInstanceLock.acquire(work.resolve("maintenance"))) {
                assertThat(released).isNotNull();
            }
            assertThatThrownBy(() -> maintenance.verifyInitializationBackup(actor,"window","missing",true,input))
                    .hasMessageContaining("二级密码");
            assertThat(Files.exists(work.resolve("database-backup/secrets/known_hosts"))).isFalse();
        }
    }

    @Test void disabledRemoteEntryRejectsBeforeReadingOrInstallingAnything() {
        assertThatThrownBy(() -> DatabaseServerBackupPlan.run(null, null, null)).hasMessageContaining("应用节点");
    }

    @Test void driftDisablesOnlyThePublishedGenerationAndPreservesAnAcceptedBackup() throws Exception {
        ToolkitConfig config=new ToolkitConfig();
        ToolkitConfig.BackupSchedule plan=config.getDatabaseBackup().getSchedule();
        plan.setEnabled(true); plan.setPublicationId("accepted");
        YamlConfigStore store=new YamlConfigStore(work.resolve("plan.vault"));
        store.save(config);
        Path marker=Files.createDirectories(work.resolve("database-backup")).resolve("automatic-running.json");
        Files.write(marker,"{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(DatabaseServerBackupPlan.disableGeneration(work,"obsolete")).isFalse();
        assertThat(DatabaseServerBackupPlan.disableGeneration(work,"accepted")).isTrue();
        assertThat(store.load().getDatabaseBackup().getSchedule().isEnabled()).isFalse();
        assertThat(store.load().getDatabaseBackup().getScheduleBinding().stopped).isTrue();
        assertThat(marker).exists();
    }

    @Test void localPublicationKeepsSiblingsAndDisablingMakesStaleCronInert() throws Exception {
        final String[] table = {"0 2 * * * /other\n"};
        DatabaseBackupCron.Table cron = new DatabaseBackupCron.Table() {
            public String read() { return table[0]; }
            public void write(String value) { table[0] = value; }
        };
        ToolkitConfig node = new ToolkitConfig();
        node.getInitialization().getDatabase().setPassword("synthetic-pass");
        DatabaseBackupService.ScheduleInput input = new DatabaseBackupService.ScheduleInput();
        input.enabled = true; input.cycle = "DAILY"; input.hour = 2; input.weekday=1;
        input.retentionCopies=5; input.retentionDays=7; input.fileVersion="9";
        input.publicationId="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String marker=" # test-owner";
        DatabaseServerBackupPlan.publish(work,work.resolve("node.vault"),node,input,cron,marker,s -> "* * * * * local-tick"+marker);
        assertThat(table[0]).contains("/other","local-tick").doesNotContain("synthetic-pass");
        YamlConfigStore vault=new YamlConfigStore(work.resolve("plan.vault"));
        assertThat(vault.load().getInitialization().getDatabase().getPassword()).isEqualTo("synthetic-pass");
        assertThat(Files.exists(work.resolve("plan.yml"))).isFalse();
        assertThat(DatabaseServerBackupPlan.disableGeneration(work,input.publicationId)).isTrue();
        input.enabled=false;input.previousPublicationId=input.publicationId;input.publicationId="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        DatabaseServerBackupPlan.publish(work,work.resolve("node.vault"),node,input,cron,marker,s -> "* * * * * local-tick"+marker);
        assertThat(vault.load().getDatabaseBackup().getSchedule().isEnabled()).isFalse();
        assertThat(table[0]).isEqualTo("0 2 * * * /other\n");
        assertThat(vault.load().getDatabaseBackup().getScheduleBinding()).isNull();
    }
}
