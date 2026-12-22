package com.mishcon.portal.provisioning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.EventPublisher;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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

/** A leaver's access removal, against a real database: every grant and membership of theirs goes, nobody else's. */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class LeaverRevocationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired JobRepository jobs;
    @Autowired DirectoryGroupRepository groups;
    @Autowired DirectoryMembershipRepository memberships;
    @Autowired DirectoryKnowledgeTransferRepository knowledgeTransfers;

    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final List<String> published = new ArrayList<>();
    final List<String> audited = new ArrayList<>();
    ProvisioningService service;

    @BeforeEach
    void setUp() {
        EventPublisher events = new EventPublisher(null, json, "test") {
            @Override public void audit(String actor, String action, String requestId, String message) {
                audited.add(action + " " + requestId);
            }
            @Override public void notify(String to, String subject, String body) {}
            @Override public void publish(String topic, String key, Object event) {
                published.add(key);
            }
        };
        LocalDirectoryService directory = new LocalDirectoryService(groups, memberships, knowledgeTransfers, events);
        Connectors connectors = new Connectors();
        service = new ProvisioningService(jobs,
                List.of(connectors.github(), connectors.directory(directory), connectors.generic()),
                null, events, json, directory);
    }

    @Test
    void revokingALeaverRemovesAllTheirAccessAndNobodyElses() throws Exception {
        group("Engineering", "aman");
        member("Engineering", "aman");
        member("Engineering", "shreya");
        group("Finance", null);
        member("Finance", "aman");

        Job leaver = job(grant("REQ-1010", "Leaver journey", "Submit my resignation", "aman", null, null, null));
        Job repo = job(grant("REQ-1011", "Grant repository access", "Write access", "aman", null, null, null));
        Job membership = job(grant("REQ-1012", "Add member to AD group", "Add a member", "manpreet",
                "Engineering", "aman", null));
        Job createdGroup = job(grant("REQ-1013", "Create an AD group", "Create a security group", "aman",
                "Engineering", null, null));
        Job policy = job(grant("REQ-1014", "OPA Configurations", "Register a team", "aman", null, null, "teams/x"));
        Job someoneElse = job(grant("REQ-1015", "Grant repository access", "Read access", "shreya", null, null, null));
        Job addedSomeoneElse = job(grant("REQ-1016", "Add member to AD group", "Add a member", "aman",
                "Engineering", "shreya", null));

        Job result = service.revoke("REQ-1010");

        assertEquals(Job.Status.REVOKED, result.status);
        assertTrue(result.message.contains("2 grants revoked, 2 group memberships removed"), result.message);
        assertTrue(result.message.contains("still owns Engineering"), result.message);
        assertEquals(Job.Status.REVOKED, status(leaver));
        assertEquals(Job.Status.REVOKED, status(repo));
        assertEquals(Job.Status.REVOKED, status(membership));
        assertEquals(Job.Status.SUCCEEDED, status(createdGroup));
        assertEquals(Job.Status.SUCCEEDED, status(policy));
        assertEquals(Job.Status.SUCCEEDED, status(someoneElse));
        assertEquals(Job.Status.SUCCEEDED, status(addedSomeoneElse));
        assertEquals(List.of("shreya"), memberships.findAll().stream().map(m -> m.username).toList());
        assertTrue(published.containsAll(List.of("REQ-1010", "REQ-1011", "REQ-1012")), published.toString());
        assertTrue(audited.contains("directory.group.owner_leaving REQ-1010"), audited.toString());
    }

    @Test
    void expiryHandlesAGrantAlreadyRemovedWithTheLeaver() throws Exception {
        Instant past = Instant.now().minusSeconds(60);
        Job leaver = job(grant("REQ-1020", "Leaver journey", "Submit my resignation", "aman", null, null, null), past);
        Job timed = job(grant("REQ-1021", "Grant repository access", "Read access", "aman", null, null, null), past);

        service.revokeExpired();

        assertEquals(Job.Status.REVOKED, status(leaver));
        assertEquals(Job.Status.REVOKED, status(timed));
        assertTrue(audited.stream().noneMatch(a -> a.startsWith("access.revoke_failed")), audited.toString());
    }

    @Test
    void leaverRemovalOnlyTouchesThePersonsOwnAccess() {
        assertEquals(ProvisioningService.LeaverRemoval.REVOKE, ProvisioningService.leaverRemoval(
                grant("R", "Request a cloud role", "Reader", "aman", null, null, null), "aman"));
        assertEquals(ProvisioningService.LeaverRemoval.KEEP, ProvisioningService.leaverRemoval(
                grant("R", "Request a cloud role", "Reader", "shreya", null, null, null), "aman"));
        assertEquals(ProvisioningService.LeaverRemoval.RECORD, ProvisioningService.leaverRemoval(
                grant("R", "Add member to AD group", "Add a member for a limited time", "hr", "G", " Aman ", null), "aman"));
        assertEquals(ProvisioningService.LeaverRemoval.KEEP, ProvisioningService.leaverRemoval(
                grant("R", "Add member to AD group", "Remove a member", "aman", "G", "aman", null), "aman"));
    }

    private Job.Status status(Job job) {
        return jobs.findById(job.id).orElseThrow().status;
    }

    private Job job(GrantRequest grant) throws Exception {
        return job(grant, null);
    }

    private Job job(GrantRequest grant, Instant expiresAt) throws Exception {
        Job j = new Job();
        j.requestId = grant.requestId();
        j.capability = grant.capability();
        j.optionName = grant.option();
        j.requester = grant.requester();
        j.connector = "test";
        j.status = Job.Status.SUCCEEDED;
        j.expiresAt = expiresAt;
        j.requestJson = json.writeValueAsString(grant);
        return jobs.save(j);
    }

    private static GrantRequest grant(String requestId, String capability, String option, String requester,
                                      String group, String target, String opaPath) {
        return new GrantRequest(requestId, "catalogue", capability, option, requester, true, 0, 0, null, null,
                opaPath, opaPath == null ? null : List.of(), group, null, target, List.of(), null, null, null);
    }

    private void group(String name, String owner) {
        DirectoryGroup g = new DirectoryGroup();
        g.name = name;
        g.canonicalName = name.toLowerCase();
        g.ownerUsername = owner;
        g.ownerCanonicalName = owner;
        g.requiredKts = new ArrayList<>();
        groups.save(g);
    }

    private void member(String group, String username) {
        DirectoryMembership m = new DirectoryMembership();
        m.groupName = group;
        m.groupCanonicalName = group.toLowerCase();
        m.username = username;
        m.userCanonicalName = username;
        memberships.save(m);
    }
}
