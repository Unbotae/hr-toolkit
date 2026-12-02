package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class BackupSshHostProbeTest {
    @Test void onlyBoundHostMayBeContactedAndStoredPinCannotBeReplaced() throws Exception {
        ToolkitConfig node=new ToolkitConfig();
        node.getInitialization().getDatabase().setHost("database.internal");
        node.getInitialization().setDatabaseVerified(true);
        assertThatThrownBy(() -> BackupSshHostProbe.checkTarget(node,"other",22)).hasMessageContaining("绑定");
        BackupSshHostProbe.checkTarget(node,"database.internal",22);
        ToolkitConfig.DatabaseBackup prior=node.getDatabaseBackup();
        prior.setHost("database.internal");prior.setSshPort(22);prior.setSshHostFingerprint("SHA256:fixture1");
        assertThatThrownBy(() -> BackupSshHostProbe.checkPin(prior,"database.internal",22,"SHA256:fixture2")).hasMessageContaining("已变化");
        BackupSshHostProbe.checkPin(prior,"database.internal",22,"SHA256:fixture1");
    }
}
