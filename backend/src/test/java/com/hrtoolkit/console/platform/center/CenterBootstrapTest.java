package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

class CenterBootstrapTest {
    @TempDir Path root;

    @Test void bootstrapIsDurableAndNeverResetsExistingAdministratorFromFile() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(root.resolve("data"))) {
            AccountService accounts = new AccountService(new JdbcAccountRepository(db), new SecretHasher(), id -> {});
            CenterBootstrap bootstrap = new CenterBootstrap(db, accounts, root);
            bootstrap.initialize();
            Path initial = root.resolve("bootstrap-admin.txt");
            String password = new String(Files.readAllBytes(initial), StandardCharsets.UTF_8).split("\n")[1];
            AccountView admin = accounts.authenticate("Administrator", password);
            assertThat(admin.isLoginResetRequired()).isTrue();
            accounts.changeLoginPassword(admin.getId(), password, "fixture-replacement-password");
            bootstrap.removeConsumedCredentials();
            assertThat(initial).doesNotExist();
            bootstrap.initialize();
            assertThat(initial).doesNotExist();
            assertThat(accounts.authenticate("Administrator", "fixture-replacement-password").getId()).isEqualTo(admin.getId());
        }
        try (ToolkitDatabase db = new ToolkitDatabase(root.resolve("data"))) {
            AccountService accounts = new AccountService(new JdbcAccountRepository(db), new SecretHasher(), id -> {});
            Path initial = root.resolve("bootstrap-admin.txt");
            Files.write(initial, ("Administrator\n" + String.join("", java.util.Collections.nCopies(32, "X")) + "\n").getBytes(StandardCharsets.UTF_8));
            new CenterBootstrap(db, accounts, root).initialize();
            assertThatThrownBy(() -> accounts.authenticate("Administrator", String.join("", java.util.Collections.nCopies(32, "X"))))
                    .isInstanceOf(SecurityException.class);
            assertThat(accounts.authenticate("Administrator", "fixture-replacement-password").isLoginResetRequired()).isFalse();
            Files.delete(initial);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(root.resolve("data"))) {
            AccountService accounts = new AccountService(new JdbcAccountRepository(db), new SecretHasher(), id -> {});
            new CenterBootstrap(db, accounts, root).initialize();
            assertThat(root.resolve("bootstrap-admin.txt")).doesNotExist();
            assertThat(accounts.authenticate("Administrator", "fixture-replacement-password").isLoginResetRequired()).isFalse();
        }
    }
}
