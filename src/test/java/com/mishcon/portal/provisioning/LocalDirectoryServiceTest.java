package com.mishcon.portal.provisioning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.HttpEventRelay;
import com.mishcon.portal.common.ProductAccessGroups;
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

    @Test
    void seedsProductAccessGroupsWithConfiguredOwner() {
        directory.ensureProductGroups();

        assertEquals("manpreet", groups.findByCanonicalName(
                ProductAccessGroups.REPOSITORY_READERS.toLowerCase()).orElseThrow().ownerUsername);
        assertEquals(ProductAccessGroups.ALL.size(), groups.count());
    }

    @Test
    void productJoinerBaselineAddsReadMembershipsOnly() {
        directory.ensureProductGroups();

        directory.addProductBaselineMembership("shraddha");

        assertEquals(ProductAccessGroups.baseline().size(), directory.groupsForUser("shraddha").size());
        assertEquals(0, directory.groupsForUser("shraddha").stream()
                .filter(group -> group.name().contains("Writers") || group.name().contains("Admins"))
                .count());
    }

    @Test
    void createsScopedProductGroupsWithConfiguredOwner() {
        String groupName = ProductAccessGroups.resourceGroup("Repository", "product-api", "Writers");

        LocalDirectoryService.GroupOwnerView owner = directory.ensureProductGroup(groupName);

        assertEquals("manpreet", owner.owner());
        assertEquals(groupName, directory.groups(groupName).get(0).name());
    }

    @Test
    void scopedGroupsFollowTheAdminOfTheirRoleGroup() {
        directory.ensureProductGroups();
        String scoped = ProductAccessGroups.resourceGroup("Confluence", "Product Docs", "Writers");
        assertEquals("manpreet", directory.ensureProductGroup(scoped).owner());

        directory.changeOwner(ownerChange(ProductAccessGroups.CONFLUENCE_WRITERS, "aman"));

        assertEquals("aman", directory.ensureProductGroup(scoped).owner());
        assertEquals("OWNER_INHERITED", assertThrows(ApiException.class,
                () -> directory.changeOwner(ownerChange(scoped, "shreya"))).code());
    }

    @Test
    void aLeaverKeepsNoMemberships() {
        directory.ensureProductGroups();
        directory.addProductBaselineMembership("shraddha");
        directory.addProductBaselineMembership("aman");

        assertEquals(ProductAccessGroups.baseline().size(), directory.removeAllMemberships("shraddha"));

        assertEquals(0, directory.groupsForUser("shraddha").size());
        assertEquals(ProductAccessGroups.baseline().size(), directory.groupsForUser("aman").size());
    }

    @Test
    void portalKtIsConfirmedPerPersonAndOnlyOnce() {
        assertEquals(false, directory.portalKt("shraddha").completed());

        LocalDirectoryService.KnowledgeTransferView first = directory.confirmPortalKt("shraddha");

        assertEquals(true, first.completed());
        assertEquals("shraddha", first.updatedBy());
        assertEquals(first.updatedAt(), directory.confirmPortalKt("shraddha").updatedAt());
        assertEquals(1, knowledgeTransfers.count());
        assertEquals(false, directory.portalKt("aman").completed());
    }

    @Test
    void oneRequestGrantsAndRevokesSeveralRepositories() {
        directory.ensureProductGroups();
        Connector connector = new Connectors().directory(directory);
        GrantRequest both = repositoryRequest("catalog-service, request-service");
        both.details().forEach((k, v) -> ProductAccessGroups.repositories(v).forEach(name ->
                directory.ensureProductGroup(ProductAccessGroups.resourceGroup("Repository", name, "Writers"))));
        directory.ensureProductGroup(ProductAccessGroups.resourceGroup("Repository", "audit-service", "Writers"));

        connector.grant(both);
        assertEquals(2, directory.groupsForUser("aman").size());

        assertEquals("ALREADY_MEMBER", assertThrows(ApiException.class,
                () -> connector.grant(repositoryRequest("audit-service, catalog-service"))).code());
        assertEquals(2, directory.groupsForUser("aman").size(), "nothing is half granted");

        connector.revoke(both);
        assertEquals(0, directory.groupsForUser("aman").size());
    }

    private static GrantRequest repositoryRequest(String repositories) {
        return new GrantRequest("REQ-1", "app_engg_catalogue", "Grant repository access", "Write access", "shraddha",
                true, 0, 0, null, null, null, null, null, null, "aman", List.of(), null, null,
                "aman", java.util.Map.of("repository", repositories));
    }

    private static GrantRequest ownerChange(String group, String owner) {
        return new GrantRequest("REQ-1", "iam_catalogue", "Create an AD group", "Change group owner", "amit",
                true, 0, 0, null, null, null, null, group, null, owner, List.of(), null, null);
    }

    @Test
    void expiredMembershipCanBeRenewed() {
        DirectoryGroup group = new DirectoryGroup();
        group.name = "Engineering-Secure";
        group.canonicalName = "engineering-secure";
        groups.save(group);
        DirectoryMembership membership = new DirectoryMembership();
        membership.groupCanonicalName = group.canonicalName;
        membership.groupName = group.name;
        membership.username = "New.Joiner";
        membership.userCanonicalName = "new.joiner";
        membership.expiresAt = Instant.parse("2020-01-01T00:00:00Z");
        memberships.save(membership);

        directory.addMember(request(), null);

        assertEquals(1, memberships.count());
        assertNull(memberships.findByGroupCanonicalNameAndUserCanonicalName(
                "engineering-secure", "new.joiner").orElseThrow().expiresAt);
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
