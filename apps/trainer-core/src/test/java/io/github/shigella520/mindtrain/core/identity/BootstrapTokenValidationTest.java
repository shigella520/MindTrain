package io.github.shigella520.mindtrain.core.identity;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class BootstrapTokenValidationTest {
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "change-me", "CHANGE-ME", "replace-with-a-long-random-token", "请替换为随机长令牌"})
    void rejectsMissingOrPlaceholderTokensWhenSecurityIsEnabled(String token) {
        assertThatThrownBy(() -> IdentityService.requireUsableToken(true, token))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("MINDTRAIN_BOOTSTRAP_TOKEN");
    }

    @Test
    void acceptsRealTokensAndSkipsCheckWhenSecurityIsDisabled() {
        assertThatCode(() -> IdentityService.requireUsableToken(true, "0f3c9a7e5b1d4c2a8e6f0b9d7c5a3e1f"))
            .doesNotThrowAnyException();
        assertThatCode(() -> IdentityService.requireUsableToken(false, "")).doesNotThrowAnyException();
    }
}
