package com.hrtoolkit.console.platform.accounts;

import org.junit.jupiter.api.Test;
import java.util.Base64;
import static org.assertj.core.api.Assertions.*;

class AccountCredentialTest {
    private final String salt = Base64.getEncoder().encodeToString(new byte[16]);
    private final String hash = Base64.getEncoder().encodeToString(new byte[32]);

    @Test void restoreRejectsPartialMalformedWeakAndUnboundedTuples() {
        assertThat(AccountCredential.restore(null, null, null)).isNull();
        assertThatThrownBy(() -> AccountCredential.restore(salt, null, 120000)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AccountCredential.restore("bad", hash, 120000)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AccountCredential.restore(salt, hash, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AccountCredential.restore(salt, hash, Integer.MAX_VALUE)).isInstanceOf(IllegalStateException.class);
        assertThat(AccountCredential.restore(salt, hash, 120000)).isNotNull();
    }
}
