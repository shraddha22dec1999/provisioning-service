package com.mishcon.portal.provisioning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProvisioningTest {
    private static GrantRequest req(boolean permanent, int months, int days) {
        return new GrantRequest("REQ-1001", "iam_catalogue", "Grant repository access", "Read access",
                "shraddha", permanent, months, days, null, null, null, null, null, null, null, null, null, null, null);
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
    void journeysAreNotDirectoryChanges() {
        Connector directory = new Connectors().directory(new LocalDirectoryService(null, null, null, null));
        assertFalse(directory.supports("Joiner journey"));
        assertFalse(directory.supports("Leaver journey"));
        assertTrue(directory.supports("Add member to AD group"));
    }

    @Test
    void handoverKtsNameTheLeaver() {
        assertEquals("Handover from shreya: Open work", JourneyPlanner.handoverName("shreya", "Open work"));
        assertEquals(128, JourneyPlanner.handoverName("shreya", "x".repeat(200)).length());
    }
}
