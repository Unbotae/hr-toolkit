package com.hrtoolkit.console.platform.auth;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class StandardCenterAccountTest {
    @TempDir Path work;
    @Test void centerOwnsBothPasswordsAndInvalidatesPreviousSessions() throws Exception {
        Path vault = work.resolve("site.vault");
        CenterAdministrator first = CenterAdministrator.openVault(vault, new ToolkitConfig());
        assertEquals(CenterAdministrator.SetupResult.INVALID_CODE, first.setup("incorrect", "user", "oldSecret1", "oldSecond1"));
        assertEquals(CenterAdministrator.SetupResult.COMPLETED, first.setup(first.setupCode(), "user", "oldSecret1", "oldSecond1"));
        CenterAdministrator actual = CenterAdministrator.openVault(vault, new ToolkitConfig());
        Session session = actual.sessions().login("user","oldSecret1").get();
        assertThrows(SecondaryUnlockService.UnlockDeniedException.class, () -> actual.verifySecondary(session,"win","oldSecret1"));
        actual.verifySecondary(session,"win","oldSecond1");
        assertThrows(SecondaryUnlockService.UnlockDeniedException.class, () -> actual.change(session,"oldSecret1","wrong",null,null,"newSecond2"));
        actual.change(session,"oldSecret1","oldSecond1","newuser","newSecret2","newSecond2");
        assertFalse(actual.sessions().find(session.getToken()).isPresent());
        assertFalse(actual.sessions().login("user","oldSecret1").isPresent());
        Session newSession = actual.sessions().login("newuser","newSecret2").get();
        actual.verifySecondary(newSession,"next","newSecond2");
    }
}
