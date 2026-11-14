package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.service.ModelExecutionPolicy;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeModelTeamRegistrationProviderTest {
    @Test void disabledDoesNotReadCatalogOrFallBackToStoreIdentity() {
        var catalog = mock(RuntimeTrustedCatalog.class);
        var provider = new RuntimeModelTeamRegistrationProvider(() -> false, catalog);
        assertThrows(RuntimeException.class, provider::requireCoordinator);
        verifyNoInteractions(catalog);
    }
    @Test void missingTemplateRejectsInsteadOfReturningLegacyCoordinator() {
        var catalog = mock(RuntimeTrustedCatalog.class);
        when(catalog.requireModelReadyRegistration()).thenReturn(ProfessionalRegistration.coordinator());
        when(catalog.template(ProfessionalRegistration.TEMPLATE_REF)).thenReturn(Optional.empty());
        assertThrows(RuntimeException.class, new RuntimeModelTeamRegistrationProvider(() -> true, catalog)::requireCoordinator);
    }
    @Test void descriptorRejectsOldIdentityAndVersionDrift() {
        assertThrows(IllegalArgumentException.class, () -> new ProfessionalRegistration("professional-coordinator",
                "team.coordinator", ProfessionalRegistration.TEMPLATE_REF, "v1"));
        assertThrows(IllegalArgumentException.class, () -> new ProfessionalRegistration(ProfessionalRegistration.IDENTITY_ID,
                ProfessionalRegistration.REGISTRATION_KEY, ProfessionalRegistration.TEMPLATE_REF, "v2"));
    }
}
