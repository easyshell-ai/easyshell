package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.DispatchConfirmation;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DispatchConfirmationHmacConfigurationTest {
    @Test void absentDeploymentKeyReturnsSafe503InsteadOfUnsignedIntentOr500() {
        var signatures = new DispatchConfirmationHmac(() -> {
            throw new IllegalArgumentException("Invalid dispatch HMAC key encoding");
        });
        assertThatThrownBy(() -> signatures.sign(new DispatchConfirmation()))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(503))
                .hasMessage("DISPATCH_CONFIRMATION_UNAVAILABLE")
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo("DISPATCH_CONFIRMATION_UNAVAILABLE"));
        var c = new DispatchConfirmation(); c.setIntentHmac("a".repeat(64));
        assertThatThrownBy(() -> signatures.valid(c)).isInstanceOf(BusinessException.class);
    }

    @Test void invalidOrTooShortKeyAlsoReturnsSafe503() {
        for (String invalid : new String[]{"not-base64!", "AA=="}) {
            assertThatThrownBy(() -> new DispatchConfirmationHmac(invalid).sign(new DispatchConfirmation()))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(503))
                    .hasMessage("DISPATCH_CONFIRMATION_UNAVAILABLE")
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo("DISPATCH_CONFIRMATION_UNAVAILABLE"));
        }
    }
}
