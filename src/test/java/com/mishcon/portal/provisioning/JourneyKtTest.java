package com.mishcon.portal.provisioning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import java.time.LocalDate;
import java.util.ArrayList;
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

/** Joiner and leaver KTs against a real database, with OPA's plans played by a fake. */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class JourneyKtTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    static final LocalDate START = LocalDate.parse("2027-01-04");

    @Autowired JobRepository jobs;
    @Autowired DirectoryGroupRepository groups;
    @Autowired DirectoryMembershipRepository memberships;
    @Autowired DirectoryKnowledgeTransferRepository knowledgeTransfers;

    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final List<String> notified = new ArrayList<>();
    LocalDirectoryService directory;
    ProvisioningService service;

    @BeforeEach
    void setUp() {
        EventPublisher events = new EventPublisher(null, json, "test") {
            @Override public void audit(String actor, String action, String requestId, String message) {}
            @Override public void notify(String to, String subject, String body) { notified.add(to + ": " + subject); }
            @Override public void publish(String topic, String key, Object event) {}
        };
        OpaClient opa = new OpaClient("http://unused") {
            @Override public Map<String, Object> query(String path, Map<String, Object> input) {
                return switch (path) {
                    case "portal/lifecycle/joiner_plan" -> Map.of("kts", List.of(
                            Map.of("name", "Meet your manager", "trainer", "manager", "day", 0),
                            Map.of("name", "Secure coding", "trainer", "amit", "day", 5)));
                    case "portal/lifecycle/leaver_plan" -> Map.of("kts", List.of(
                            Map.of("name", "Open work", "trainer", "leaver", "day", -5)));
                    case "portal/profile/profile" -> Map.of("l1", List.of("manpreet"));
                    default -> Map.of();
                };
            }
        };
        directory = new LocalDirectoryService(groups, memberships, knowledgeTransfers, events);
        JourneyPlanner planner = new JourneyPlanner(opa, directory, events);
        Connectors connectors = new Connectors();
        service = new ProvisioningService(jobs, List.of(connectors.directory(directory), connectors.lifecycle(planner),
                connectors.generic()), opa, events, json, directory);
        DirectoryGroup group = new DirectoryGroup();
        group.name = "Product-Engineers";
        group.canonicalName = "product-engineers";
        group.requiredKts = new ArrayList<>(List.of("Secure coding"));
        groups.save(group);
    }

    @Test
    void aJoinerGetsTheirKtsWithDueDatesAndTrainers() {
        Job job = service.grant(journey("REQ-2001", "Joiner journey", "ishaan", "manpreet", START));

        assertEquals(Job.Status.SUCCEEDED, job.status);
        assertEquals("lifecycle", job.connector);
        List<LocalDirectoryService.JourneyKtView> kts = directory.journeyKts("REQ-2001");
        assertEquals(List.of("Meet your manager", "Secure coding"), kts.stream().map(LocalDirectoryService.JourneyKtView::name).toList());
        assertEquals("manpreet", kts.get(0).trainer());
        assertEquals(START, kts.get(0).dueDate());
        assertEquals(START.plusDays(5), kts.get(1).dueDate());
        assertEquals("SCHEDULED", kts.get(1).status());
        assertTrue(notified.contains("amit: KT to give: Secure coding"));
    }

    @Test
    void aMembershipWaitsForItsKtAndGoesThroughWhenItIsComplete() {
        service.grant(journey("REQ-2001", "Joiner journey", "ishaan", "manpreet", START));
        Job waiting = service.grant(membership("REQ-2002", "ishaan"));
        assertEquals(Job.Status.PENDING_KT, waiting.status);
        assertTrue(waiting.message.startsWith(ProvisioningService.WAITING_FOR_KTS), waiting.message);

        service.completeJourneyKt("REQ-2001", "Meet your manager", true, "Met on day one", "manpreet");
        assertEquals(0, memberships.count());

        service.completeJourneyKt("REQ-2001", "Secure coding", true, "Session on 9 Jan", "amit");
        assertEquals(1, memberships.count());
        assertEquals(Job.Status.SUCCEEDED, jobs.findByRequestIdOrderByIdDesc("REQ-2002").get(0).status);
    }

    @Test
    void aLeaverHandsOverToTheirBackupOwner() {
        LocalDate lastDay = LocalDate.parse("2027-01-29");
        service.grant(journey("REQ-3001", "Leaver journey", "shreya", "aman", lastDay));

        List<LocalDirectoryService.JourneyKtView> kts = directory.journeyKts("REQ-3001");
        assertEquals(1, kts.size());
        assertEquals("Handover from shreya: Open work", kts.get(0).name());
        assertEquals("aman", kts.get(0).attendee());
        assertEquals("shreya", kts.get(0).trainer());
        assertEquals(lastDay.minusDays(5), kts.get(0).dueDate());
    }

    @Test
    void aLeaversOwnOpenKtsAreCancelledWhenTheyGo() {
        service.grant(journey("REQ-2001", "Joiner journey", "ishaan", "manpreet", START));
        service.grant(journey("REQ-3001", "Leaver journey", "ishaan", "manpreet", START.plusDays(30)));

        service.revoke("REQ-3001");

        assertTrue(directory.journeyKts("REQ-2001").stream().allMatch(k -> k.status().equals("CANCELLED")));
        assertEquals(Job.Status.REVOKED, jobs.findByRequestIdOrderByIdDesc("REQ-2001").get(0).status);
    }

    private static GrantRequest journey(String id, String capability, String person, String backup, LocalDate date) {
        return new GrantRequest(id, "people_lifecycle_catalogue", capability, "Start", person, true, 0, 0,
                null, null, null, null, null, null, null, List.of(), null, backup, date);
    }

    private static GrantRequest membership(String id, String person) {
        return new GrantRequest(id, "iam_catalogue", "Add member to AD group", "Add a member", person, true, 0, 0,
                null, null, null, null, "Product-Engineers", null, person, List.of(), null, "manpreet", null);
    }

    @Test
    void oldWaitingJobsBecomePendingKt() {
        Job old = new Job();
        old.requestId = "REQ-77";
        old.connector = "directory";
        old.status = Job.Status.FAILED;
        old.message = ProvisioningService.WAITING_FOR_KTS + "Required knowledge transfers are incomplete";
        old.requestJson = "{}";
        old.createdAt = java.time.Instant.now();
        jobs.save(old);

        assertEquals(1, service.convertLegacyPendingKt());
        assertEquals(Job.Status.PENDING_KT, jobs.findById(old.id).orElseThrow().status);
        assertEquals(0, service.convertLegacyPendingKt());
    }

    @Test
    void theStatusConstraintAllowsEveryStatus() {
        for (Job.Status status : Job.Status.values()) {
            assertTrue(StatusConstraintMigration.sql().contains("'" + status.name() + "'"), status.name());
        }
    }
}
