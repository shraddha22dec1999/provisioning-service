package com.mishcon.portal.provisioning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.HttpEventRelay;
import java.time.Instant;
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

@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class LocalDirectoryServiceTest {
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

    LocalDirectoryService directory;

    @BeforeEach
    void setUp() {
        directory = new LocalDirectoryService(groups, memberships, knowledgeTransfers,
                new EventPublisher(null, new ObjectMapper(), "test", true, new HttpEventRelay("", "")) {
                    @Override
                    public void audit(String actor, String action, String requestId, String message) {}
                });
    }

    @Test
    void missingKnowledgeTransferBlocksMembershipProvisioning() {
        groups.save(groupWithRequiredKt());

        ApiException error = assertThrows(ApiException.class, () -> directory.addMember(request(), null));

        assertEquals("KT_INCOMPLETE", error.code());
        assertEquals(0, memberships.count());
    }

    @Test
    void completedKnowledgeTransferAllowsMembershipProvisioning() {
        groups.save(groupWithRequiredKt());
        DirectoryKnowledgeTransfer kt = new DirectoryKnowledgeTransfer();
        kt.username = "New.Joiner";
        kt.userCanonicalName = "new.joiner";
        kt.ktName = "Secure-Coding";
        kt.ktCanonicalName = "secure-coding";
        kt.completed = true;
        kt.updatedBy = "super_admin_1";
        knowledgeTransfers.save(kt);

        directory.addMember(request(), Instant.parse("2026-12-31T00:00:00Z"));

        assertEquals(1, memberships.count());
        assertEquals("new.joiner", memberships.findAll().get(0).userCanonicalName);
    }

    @Test
    void groupAndUserLookupsUseCaseInsensitiveNames() {
        DirectoryGroup group = groups.save(groupWithRequiredKt());
        DirectoryMembership member = new DirectoryMembership();
        member.groupCanonicalName = group.canonicalName;
        member.groupName = group.name;
        member.username = "New.Joiner";
        member.userCanonicalName = "new.joiner";
        memberships.save(member);

        assertEquals("New.Joiner", directory.members("engineering-secure").get(0).username());
        assertEquals("Engineering-Secure", directory.groupsForUser("NEW.JOINER").get(0).name());
    }

    private static DirectoryGroup groupWithRequiredKt() {
        DirectoryGroup group = new DirectoryGroup();
        group.name = "Engineering-Secure";
        group.canonicalName = "engineering-secure";
        group.requiredKts = List.of("Secure-Coding");
        return group;
    }

    private static GrantRequest request() {
        return new GrantRequest("REQ-1001", "iam_catalogue", "Add member to AD group", "Add a member",
                "approver", true, 0, 0, null, null, null, null, "Engineering-Secure", null,
                "New.Joiner", List.of(), null, null);
    }
}
