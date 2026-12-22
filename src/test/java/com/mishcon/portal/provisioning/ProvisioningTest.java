package com.mishcon.portal.provisioning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProvisioningTest {
    private static GrantRequest req(boolean permanent, int months, int days) {
        return new GrantRequest("REQ-1001", "iam_catalogue", "Grant repository access", "Read access",
                "shraddha", permanent, months, days, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void permanentAccessNeverExpires() {
        assertNull(ProvisioningService.expiry(req(true, 0, 0), Instant.parse("2026-11-23T00:00:00Z")));
    }

    @Test
    void monthsAndDaysAreAddedToTheStart() {
        Instant end = ProvisioningService.expiry(req(false, 2, 10), Instant.parse("2026-11-23T00:00:00Z"));
        assertEquals(Instant.parse("2027-02-02T00:00:00Z"), end);
    }

    @Test
    void lifecycleJourneysUseTheLocalLifecycleConnector() {
        Connector connector = new Connectors().directory(new LocalDirectoryService(
                null, null, null, null));
        GrantRequest joiner = new GrantRequest("REQ-2001", "people_lifecycle_catalogue",
                "Joiner journey", "Start joiner onboarding", "hr", true, 0, 0,
                null, null, null, null, null, null, null, List.of(), null, null);

        assertEquals("directory-local", connector.name());
        assertEquals("Started joiner onboarding for hr in the local lifecycle simulator",
                connector.grant(joiner));
    }
}
