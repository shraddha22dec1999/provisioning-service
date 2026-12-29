package com.mishcon.portal.provisioning;

import static com.mishcon.portal.common.CloudCatalogue.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.events.PersonChange;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The Cloud cards from grant to clean-up, against a real database. */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class CloudServiceTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired DirectoryGroupRepository groups;
    @Autowired DirectoryMembershipRepository memberships;
    @Autowired DirectoryKnowledgeTransferRepository knowledgeTransfers;
    @Autowired CloudEnvironmentRepository environments;
    @Autowired CloudResourceGroupRepository resourceGroups;
    @Autowired JobRepository jobs;

    LocalDirectoryService directory;
    ProvisioningService service;
    int next = 1;

    @BeforeEach
    void setUp() {
        EventPublisher events = mock(EventPublisher.class);
        OpaClient opa = mock(OpaClient.class);
        when(opa.getData(anyString())).thenReturn(List.of());
        ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
        directory = new LocalDirectoryService(groups, memberships, knowledgeTransfers, events);
        CloudService cloud = new CloudService(environments, resourceGroups, directory, jobs, json);
        cloud.ensureGroups();
        Connectors others = new Connectors();
        service = new ProvisioningService(jobs, List.of(cloud, others.directory(directory), others.cloud(), others.generic()),
                opa, events, json, directory);
    }

    @Test
    void anEnvironmentIsCreatedResizedExtendedAndDecommissioned() {
        Job created = create("orders-dev", 1);
        Instant end = environments.findById("orders-dev").orElseThrow().expiresAt;
        assertEquals("Development", environments.findById("orders-dev").orElseThrow().account);

        assertDone(run(PROVISION, RESIZE, "aman", null, true, 0,
                Map.of("environmentName", "orders-dev", "size", "Large", "extendBy", "30 days")));
        CloudEnvironment changed = environments.findById("orders-dev").orElseThrow();
        assertEquals("Large", changed.size);
        assertEquals(end.plus(30, ChronoUnit.DAYS), changed.expiresAt);
        assertEquals(end.plus(30, ChronoUnit.DAYS), jobs.findById(created.id).orElseThrow().expiresAt);

        assertDone(run(PROVISION, DECOMMISSION, "aman", null, true, 0, Map.of("environmentName", "orders-dev")));
        assertFalse(environments.existsById("orders-dev"));
        assertEquals(Job.Status.REVOKED, jobs.findById(created.id).orElseThrow().status);
        create("orders-dev", 1);
    }

    @Test
    void anEnvironmentGoesWhenItsTimeIsUpButNotWhenItsRequesterLeaves() {
        Job created = create("orders-dev", 1);
        run(REQUEST_ROLE, "Reader", "aman", null, false, 1, Map.of("account", "Test"));

        PersonChange leaving = new PersonChange(PersonChange.Action.LEAVE, "aman", "Aman", null, null, LocalDate.now());
        service.grant(new GrantRequest("REQ-LEAVE", "iam_catalogue", "Offboard a leaver", "Offboard an employee", "manpreet",
                true, 0, 0, null, null, null, null, null, null, null, null, null, leaving));
        assertTrue(environments.existsById("orders-dev"));
        assertFalse(directory.isMember("Cloud-Account-Test-Readers", "aman"));

        created.expiresAt = Instant.now().minusSeconds(5);
        jobs.save(created);
        service.revokeExpired();
        assertFalse(environments.existsById("orders-dev"));
    }

    @Test
    void impossibleRequestsFailAndChangeNothing() {
        create("orders-dev", 1);
        assertFailed("already exists", run(PROVISION, CREATE_DEV, "shreya", null, true, 0, environment("orders-dev")));
        assertEquals("aman", environments.findById("orders-dev").orElseThrow().requestedBy);
        assertFailed("not found", run(PROVISION, DECOMMISSION, "aman", null, true, 0, Map.of("environmentName", "nothing")));
        assertFailed("different size", run(PROVISION, RESIZE, "aman", null, true, 0,
                Map.of("environmentName", "orders-dev", "size", "Small", "extendBy", KEEP_END)));
        run(PROVISION, CREATE_PROD, "aman", null, true, 0, environment("orders-prod"));
        assertFailed("no end date", run(PROVISION, RESIZE, "aman", null, true, 0,
                Map.of("environmentName", "orders-prod", "size", KEEP_SIZE, "extendBy", "30 days")));
        assertFailed("no role", run(MANAGE_ACCESS, REVOKE_ACCESS, "aman", null, true, 0, Map.of("account", "Test")));
    }

    @Test
    void aResourceGroupIsCreatedRetaggedAndDeleted() {
        Job created = run(RESOURCE_GROUP, CREATE_GROUP, "aman", null, true, 0, Map.of("resourceGroupName", "orders-rg",
                "account", "Test", "region", "UK South", "application", "Orders", "costCentre", "CC-5120", "monthlyBudget", "500"));
        assertDone(created);
        assertDone(run(RESOURCE_GROUP, SET_TAGS, "aman", null, true, 0, Map.of("resourceGroupName", "orders-rg",
                "application", "Orders v2", "costCentre", "CC-4410", "monthlyBudget", "900")));
        CloudResourceGroup group = resourceGroups.findById("orders-rg").orElseThrow();
        assertEquals("CC-4410", group.costCentre);
        assertEquals(900, group.monthlyBudget);
        assertEquals("Test", group.account);
        assertDone(run(RESOURCE_GROUP, DELETE_GROUP, "aman", null, true, 0, Map.of("resourceGroupName", "orders-rg")));
        assertFalse(resourceGroups.existsById("orders-rg"));
        assertEquals(Job.Status.REVOKED, jobs.findById(created.id).orElseThrow().status);
    }

    @Test
    void accessIsGivenToThePersonItIsForThenChangedAndRevoked() {
        Job reader = run(MANAGE_ACCESS, GRANT_ACCESS, "aman", "shreya", true, 0, Map.of("account", "Test", "role", "Reader"));
        assertDone(reader);
        assertTrue(directory.isMember("Cloud-Account-Test-Readers", "shreya"));
        assertFalse(directory.isMember("Cloud-Account-Test-Readers", "aman"));
        run(REQUEST_ROLE, "Reader", "shreya", null, false, 1, Map.of("account", "Development"));

        Job contributor = run(MANAGE_ACCESS, CHANGE_ROLE, "aman", "shreya", true, 0,
                Map.of("account", "Test", "role", "Contributor"));
        assertDone(contributor);
        assertFalse(directory.isMember("Cloud-Account-Test-Readers", "shreya"));
        assertTrue(directory.isMember("Cloud-Account-Test-Contributors", "shreya"));
        assertEquals(Job.Status.REVOKED, jobs.findById(reader.id).orElseThrow().status);

        assertDone(run(MANAGE_ACCESS, REVOKE_ACCESS, "aman", "shreya", true, 0, Map.of("account", "Test")));
        assertFalse(directory.isMember("Cloud-Account-Test-Contributors", "shreya"));
        assertEquals(Job.Status.REVOKED, jobs.findById(contributor.id).orElseThrow().status);
        assertTrue(directory.isMember("Cloud-Account-Development-Readers", "shreya"));
    }

    @Test
    void renewedAccessSurvivesTheCleanUpOfTheExpiredGrant() {
        Job first = run(REQUEST_ROLE, OWNER, "aman", null, false, 1, Map.of("account", "Production"));
        Instant past = Instant.now().minusSeconds(5);
        first.expiresAt = past;
        jobs.save(first);
        memberships.findAll().forEach(m -> { m.expiresAt = past; memberships.save(m); });

        Job second = run(REQUEST_ROLE, OWNER, "aman", null, false, 1, Map.of("account", "Production"));
        assertDone(second);
        assertNotNull(second.expiresAt);
        service.revokeExpired();
        assertTrue(directory.isMember("Cloud-Account-Production-Owners", "aman"));
    }

    @Test
    void requestsFromBeforeTheCardsAskedForDetailsAreStillSimulated() {
        Job old = run(PROVISION, CREATE_DEV, "aman", null, true, 0, Map.of());
        assertEquals("cloud", old.connector);
        assertDone(old);
        assertNull(old.expiresAt);
        assertEquals(0, environments.count());
    }

    private Job create(String name, int months) {
        Job j = run(PROVISION, CREATE_DEV, "aman", null, false, months, environment(name));
        assertDone(j);
        return j;
    }

    private static Map<String, String> environment(String name) {
        return Map.of("environmentName", name, "application", "Orders", "region", "UK South", "size", "Small");
    }

    private Job run(String capability, String option, String requester, String target, boolean permanent, int months,
                    Map<String, String> details) {
        return service.grant(new GrantRequest("REQ-" + next++, ID, capability, option, requester, permanent, months, 0,
                null, null, null, null, null, null, null, null, null, null, target, details));
    }

    private static void assertDone(Job j) {
        assertEquals(Job.Status.SUCCEEDED, j.status, j.message);
    }

    private static void assertFailed(String reason, Job j) {
        assertEquals(Job.Status.FAILED, j.status);
        assertTrue(j.message.contains(reason), j.message);
    }
}
