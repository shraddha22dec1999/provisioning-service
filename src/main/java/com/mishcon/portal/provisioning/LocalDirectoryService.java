package com.mishcon.portal.provisioning;

import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.ProductAccessGroups;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Local directory simulator for development. It never connects to or changes Active Directory.
 */
@Service
public class LocalDirectoryService {
    private final DirectoryGroupRepository groups;
    private final DirectoryMembershipRepository memberships;
    private final DirectoryKnowledgeTransferRepository knowledgeTransfers;
    private final EventPublisher events;

    public LocalDirectoryService(DirectoryGroupRepository groups, DirectoryMembershipRepository memberships,
                                 DirectoryKnowledgeTransferRepository knowledgeTransfers, EventPublisher events) {
        this.groups = groups;
        this.memberships = memberships;
        this.knowledgeTransfers = knowledgeTransfers;
        this.events = events;
    }

    public record GroupView(String name, String description, String owner, List<String> requiredKts,
                            long memberCount) {}
    public record MemberView(String username, Instant addedAt, Instant expiresAt) {}
    public record KnowledgeTransferView(String name, boolean completed, String evidence, String updatedBy,
                                        Instant updatedAt) {}
    public record ExistingGroup(String name, String description, List<String> requiredKts, List<String> members) {}
    public record GroupOwnerView(String owner) {}
    public record ProductGroupView(String name, String description, String owner) {}

    @Transactional(readOnly = true)
    public List<GroupView> groups(String query) {
        String filter = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        return groups.findAllByOrderByCanonicalNameAsc().stream()
                .filter(g -> filter.isEmpty() || g.canonicalName.contains(filter))
                .map(this::view)
                .toList();
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void ensureProductGroups() {
        for (ProductAccessGroups.Definition definition : ProductAccessGroups.ALL) {
            String key = canonical(definition.name(), "group name", 128);
            if (groups.findByCanonicalName(key).isPresent()) continue;
            DirectoryGroup group = new DirectoryGroup();
            group.name = definition.name();
            group.canonicalName = key;
            group.description = definition.description();
            group.ownerUsername = ProductAccessGroups.DEFAULT_OWNER;
            group.ownerCanonicalName = canonical(group.ownerUsername, "owner username", 256);
            groups.save(group);
        }
    }

    /** Creates the group when it is not there yet. */
    @Transactional
    public void ensureGroup(String name, String description) {
        String key = canonical(name, "group name", 128);
        if (groups.findByCanonicalName(key).isPresent()) return;
        DirectoryGroup group = new DirectoryGroup();
        group.name = name;
        group.canonicalName = key;
        group.description = description;
        groups.save(group);
    }

    @Transactional(readOnly = true)
    public boolean isMember(String groupName, String username) {
        return memberships.findByGroupCanonicalNameAndUserCanonicalName(canonical(groupName, "group name", 128),
                        canonical(username, "username", 256))
                .filter(m -> m.expiresAt == null || m.expiresAt.isAfter(Instant.now())).isPresent();
    }

    @Transactional
    public GroupOwnerView ensureProductGroup(String name) {
        String groupName = required(name, "group name", 128);
        if (!groupName.startsWith("Product-")) {
            throw ApiException.badRequest("BAD_PRODUCT_GROUP", "Only Product access groups can be created internally");
        }
        String key = canonical(groupName, "group name", 128);
        String roleGroup = ProductAccessGroups.roleGroupOf(groupName);
        String owner = roleGroup == null ? ProductAccessGroups.DEFAULT_OWNER
                : groups.findByCanonicalName(canonical(roleGroup, "group name", 128))
                        .map(g -> g.ownerUsername).orElse(ProductAccessGroups.DEFAULT_OWNER);
        DirectoryGroup group = groups.findByCanonicalName(key).orElseGet(() -> {
            DirectoryGroup created = new DirectoryGroup();
            created.name = groupName;
            created.canonicalName = key;
            created.description = "Scoped Product access group: " + groupName;
            created.ownerUsername = owner;
            created.ownerCanonicalName = canonical(owner, "owner username", 256);
            return groups.save(created);
        });
        // Scoped groups follow their role group, so changing its admin moves every later approval.
        if (roleGroup != null && !owner.equals(group.ownerUsername)) {
            group.ownerUsername = owner;
            group.ownerCanonicalName = canonical(owner, "owner username", 256);
            groups.save(group);
        }
        return new GroupOwnerView(group.ownerUsername);
    }

    @Transactional(readOnly = true)
    public List<MemberView> members(String groupName) {
        DirectoryGroup group = requireGroup(groupName);
        Instant now = Instant.now();
        return memberships.findAllByGroupCanonicalNameOrderByUserCanonicalNameAsc(group.canonicalName).stream()
                .filter(m -> m.expiresAt == null || m.expiresAt.isAfter(now))
                .map(m -> new MemberView(m.username, m.addedAt, m.expiresAt))
                .toList();
    }

    @Transactional(readOnly = true)
    public GroupOwnerView groupOwner(String groupName) {
        return new GroupOwnerView(requireGroup(groupName).ownerUsername);
    }

    /** The Product role groups and who administers (approves for) each one. */
    @Transactional(readOnly = true)
    public List<ProductGroupView> productRoleGroups() {
        return ProductAccessGroups.ALL.stream()
                .flatMap(d -> groups.findByCanonicalName(canonical(d.name(), "group name", 128)).stream())
                .map(g -> new ProductGroupView(g.name, g.description, g.ownerUsername)).toList();
    }

    /** A leaver keeps no group access, including baseline groups that no request granted. */
    @Transactional
    public int removeAllMemberships(String username) {
        List<DirectoryMembership> held = memberships
                .findAllByUserCanonicalNameOrderByGroupCanonicalNameAsc(canonical(username, "username", 256));
        memberships.deleteAll(held);
        if (!held.isEmpty()) {
            events.audit("system", "directory.member.removed", null,
                    "Removed " + username + " from " + held.size() + " local directory group(s): has left");
        }
        return held.size();
    }

    /** Adds the person to every group, or to none when they already hold one of them. */
    @Transactional(noRollbackFor = ApiException.class)
    public void addToGroups(GrantRequest request, List<String> groupNames, Instant expiresAt) {
        for (String name : groupNames) {
            DirectoryGroup group = requireGroup(name);
            String user = request.forGroup(name).directoryTargetUser();
            memberships.findByGroupCanonicalNameAndUserCanonicalName(group.canonicalName,
                            canonical(user, "target username", 256))
                    .filter(m -> m.expiresAt == null || m.expiresAt.isAfter(Instant.now()))
                    .ifPresent(m -> {
                        throw ApiException.conflict("ALREADY_MEMBER", user + " is already a member of " + group.name);
                    });
        }
        groupNames.forEach(name -> addMember(request.forGroup(name), expiresAt));
    }

    /** For revocations: the membership may already be gone, for example because the person left. */
    @Transactional
    public void removeMemberIfPresent(GrantRequest request) {
        String group = canonical(request.directoryGroupName(), "group name", 128);
        String user = canonical(request.directoryTargetUser(), "target username", 256);
        if (memberships.findByGroupCanonicalNameAndUserCanonicalName(group, user).isPresent()) {
            removeMember(request);
        }
    }

    @Transactional
    public void addProductBaselineMembership(String username) {
        for (String groupName : ProductAccessGroups.baseline()) {
            DirectoryGroup group = requireGroup(groupName);
            String userKey = canonical(username, "username", 256);
            if (memberships.findByGroupCanonicalNameAndUserCanonicalName(group.canonicalName, userKey).isEmpty()) {
                memberships.save(membership(group, username, null));
            }
        }
    }

    @Transactional(readOnly = true)
    public List<GroupView> groupsForUser(String username) {
        String userKey = canonical(username, "username", 256);
        Instant now = Instant.now();
        Map<String, DirectoryGroup> result = new LinkedHashMap<>();
        memberships.findAllByUserCanonicalNameOrderByGroupCanonicalNameAsc(userKey).stream()
                .filter(m -> m.expiresAt == null || m.expiresAt.isAfter(now))
                .forEach(m -> groups.findByCanonicalName(m.groupCanonicalName).ifPresent(g -> result.put(g.canonicalName, g)));
        return result.values().stream().map(this::view).toList();
    }

    @Transactional(readOnly = true)
    public List<KnowledgeTransferView> knowledgeTransfers(String groupName, String username) {
        DirectoryGroup group = requireGroup(groupName);
        String userKey = canonical(username, "username", 256);
        return group.requiredKts.stream().map(kt -> knowledgeTransfers
                .findByUserCanonicalNameAndKtCanonicalName(userKey, canonical(kt, "KT name", 128))
                .map(LocalDirectoryService::view)
                .orElseGet(() -> new KnowledgeTransferView(kt, false, null, null, null)))
                .toList();
    }

    @Transactional(noRollbackFor = ApiException.class)
    public GroupView registerExisting(ExistingGroup input, String actor) {
        String name = required(input.name(), "group name", 128);
        String key = canonical(name, "group name", 128);
        if (groups.findByCanonicalName(key).isPresent()) {
            throw ApiException.conflict("GROUP_EXISTS", "That group is already in the local directory inventory");
        }
        DirectoryGroup group = new DirectoryGroup();
        group.name = name;
        group.canonicalName = key;
        group.description = input.description() == null ? "" : input.description().trim();
        group.requiredKts = normalizeKts(input.requiredKts());
        List<String> existingMembers = normalizeUsers(input.members());
        DirectoryGroup saved = groups.save(group);
        for (String username : existingMembers) {
            memberships.save(membership(saved, username, null));
        }
        events.audit(actor, "directory.group.registered", null,
                "Registered existing group " + name + " in the local simulator with " + existingMembers.size() + " members");
        return view(saved);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public GroupView createGroup(GrantRequest request) {
        String name = required(request.directoryGroupName(), "group name", 128);
        String key = canonical(name, "group name", 128);
        if (groups.findByCanonicalName(key).isPresent()) {
            throw ApiException.conflict("GROUP_EXISTS", "A group with that name already exists");
        }
        DirectoryGroup group = new DirectoryGroup();
        group.name = name;
        group.canonicalName = key;
        group.description = required(request.directoryGroupDescription(), "group description", 1000);
        group.requiredKts = normalizeKts(request.directoryRequiredKts());
        DirectoryGroup saved = groups.save(group);
        events.audit(request.requester(), "directory.group.created", request.requestId(),
                "Created local directory group " + name);
        return view(saved);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void addMember(GrantRequest request, Instant expiresAt) {
        DirectoryGroup group = requireGroup(request.directoryGroupName());
        String username = required(request.directoryTargetUser(), "target username", 256);
        String userKey = canonical(username, "target username", 256);
        List<String> incomplete = group.requiredKts.stream()
                .filter(kt -> knowledgeTransfers.findByUserCanonicalNameAndKtCanonicalName(
                        userKey, canonical(kt, "KT name", 128)).map(k -> !k.completed).orElse(true))
                .toList();
        if (!incomplete.isEmpty()) {
            throw ApiException.conflict("KT_INCOMPLETE", "Required knowledge transfers are incomplete for "
                    + username + ": " + String.join(", ", incomplete));
        }
        var existing = memberships.findByGroupCanonicalNameAndUserCanonicalName(group.canonicalName, userKey);
        if (existing.isPresent()) {
            DirectoryMembership membership = existing.get();
            if (membership.expiresAt == null || membership.expiresAt.isAfter(Instant.now())) {
                throw ApiException.conflict("ALREADY_MEMBER", username + " is already a member of " + group.name);
            }
            membership.username = username;
            membership.addedAt = Instant.now();
            membership.expiresAt = expiresAt;
            memberships.save(membership);
            events.audit(request.requester(), "directory.member.added", request.requestId(),
                    "Renewed " + username + "'s membership in local directory group " + group.name);
            return;
        }
        memberships.save(membership(group, username, expiresAt));
        events.audit(request.requester(), "directory.member.added", request.requestId(),
                "Added " + username + " to local directory group " + group.name);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void removeMember(GrantRequest request) {
        DirectoryGroup group = requireGroup(request.directoryGroupName());
        String username = required(request.directoryTargetUser(), "target username", 256);
        DirectoryMembership membership = memberships.findByGroupCanonicalNameAndUserCanonicalName(
                group.canonicalName, canonical(username, "target username", 256))
                .orElseThrow(() -> ApiException.notFound(username + " in group " + group.name));
        memberships.delete(membership);
        events.audit(request.requester(), "directory.member.removed", request.requestId(),
                "Removed " + username + " from local directory group " + group.name);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void changeOwner(GrantRequest request) {
        DirectoryGroup group = requireGroup(request.directoryGroupName());
        String roleGroup = ProductAccessGroups.roleGroupOf(group.name);
        if (roleGroup != null) {
            throw ApiException.badRequest("OWNER_INHERITED",
                    group.name + " takes its admin from " + roleGroup + "; change the owner of that group instead");
        }
        String owner = required(request.directoryTargetUser(), "new owner username", 256);
        group.ownerUsername = owner;
        group.ownerCanonicalName = canonical(owner, "new owner username", 256);
        groups.save(group);
        events.audit(request.requester(), "directory.group.owner_changed", request.requestId(),
                "Changed owner of local directory group " + group.name + " to " + owner);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public KnowledgeTransferView updateKnowledgeTransfer(String username, String ktName, boolean completed,
                                                        String evidence, String actor) {
        String user = required(username, "username", 256);
        String userKey = canonical(user, "username", 256);
        String kt = required(ktName, "KT name", 128);
        String ktKey = canonical(kt, "KT name", 128);
        boolean requiredByGroup = groups.findAllByOrderByCanonicalNameAsc().stream()
                .flatMap(g -> g.requiredKts.stream())
                .anyMatch(existing -> canonical(existing, "KT name", 128).equals(ktKey));
        if (!requiredByGroup) {
            throw ApiException.badRequest("UNKNOWN_KT", "This KT is not required by any registered directory group");
        }
        String proof = evidence == null ? "" : evidence.trim();
        if (completed && proof.isBlank()) {
            throw ApiException.badRequest("EVIDENCE_REQUIRED", "Provide a PeopleHub reference or other completion evidence");
        }
        DirectoryKnowledgeTransfer record = knowledgeTransfers
                .findByUserCanonicalNameAndKtCanonicalName(userKey, ktKey)
                .orElseGet(DirectoryKnowledgeTransfer::new);
        record.username = user;
        record.userCanonicalName = userKey;
        record.ktName = kt;
        record.ktCanonicalName = ktKey;
        record.completed = completed;
        record.evidence = proof;
        record.updatedBy = required(actor, "actor", 256);
        record.updatedAt = Instant.now();
        DirectoryKnowledgeTransfer saved = knowledgeTransfers.save(record);
        events.audit(actor, completed ? "directory.kt.completed" : "directory.kt.reopened", null,
                (completed ? "Marked " : "Reopened ") + kt + " for " + user
                        + (completed ? "; completion evidence recorded" : ""));
        return view(saved);
    }

    /** The KT document about this portal, shown on the Knowledge & learning page. */
    static final String PORTAL_KT = "Self-Service-Portal-Introduction";

    @Transactional(readOnly = true)
    public KnowledgeTransferView portalKt(String username) {
        return knowledgeTransfers.findByUserCanonicalNameAndKtCanonicalName(
                        canonical(username, "username", 256), canonical(PORTAL_KT, "KT name", 128))
                .map(LocalDirectoryService::view)
                .orElseGet(() -> new KnowledgeTransferView(PORTAL_KT, false, null, null, null));
    }

    /** Records that this person says they have read the portal KT. Keeps the first confirmation. */
    @Transactional
    public KnowledgeTransferView confirmPortalKt(String username) {
        KnowledgeTransferView existing = portalKt(username);
        if (existing.completed()) return existing;
        String user = required(username, "username", 256);
        DirectoryKnowledgeTransfer record = new DirectoryKnowledgeTransfer();
        record.username = user;
        record.userCanonicalName = canonical(user, "username", 256);
        record.ktName = PORTAL_KT;
        record.ktCanonicalName = canonical(PORTAL_KT, "KT name", 128);
        record.completed = true;
        record.evidence = "Confirmed as read in the portal";
        record.updatedBy = user;
        record.updatedAt = Instant.now();
        DirectoryKnowledgeTransfer saved = knowledgeTransfers.save(record);
        events.audit(user, "kt.confirmed", null, "Confirmed they have read the KT document " + PORTAL_KT);
        return view(saved);
    }

    private DirectoryGroup requireGroup(String name) {
        String key = canonical(name, "group name", 128);
        return groups.findByCanonicalName(key).orElseThrow(() -> ApiException.notFound("Directory group " + name));
    }

    private GroupView view(DirectoryGroup group) {
        long count = memberships.findAllByGroupCanonicalNameOrderByUserCanonicalNameAsc(group.canonicalName).stream()
                .filter(m -> m.expiresAt == null || m.expiresAt.isAfter(Instant.now()))
                .count();
        return new GroupView(group.name, group.description, group.ownerUsername, List.copyOf(group.requiredKts), count);
    }

    private static KnowledgeTransferView view(DirectoryKnowledgeTransfer transfer) {
        return new KnowledgeTransferView(transfer.ktName, transfer.completed, transfer.evidence,
                transfer.updatedBy, transfer.updatedAt);
    }

    private static DirectoryMembership membership(DirectoryGroup group, String username, Instant expiresAt) {
        DirectoryMembership member = new DirectoryMembership();
        member.groupCanonicalName = group.canonicalName;
        member.groupName = group.name;
        member.username = username;
        member.userCanonicalName = canonical(username, "username", 256);
        member.expiresAt = expiresAt;
        return member;
    }

    private static List<String> normalizeKts(List<String> values) {
        if (values == null) return new ArrayList<>();
        if (values.size() > 50) {
            throw ApiException.badRequest("TOO_MANY_KTS", "A group can require at most 50 KTs");
        }
        Map<String, String> unique = new LinkedHashMap<>();
        for (String value : values) {
            String kt = required(value, "KT name", 128);
            unique.putIfAbsent(canonical(kt, "KT name", 128), kt);
        }
        return new ArrayList<>(unique.values());
    }

    private static List<String> normalizeUsers(List<String> values) {
        if (values == null) return List.of();
        Map<String, String> unique = new LinkedHashMap<>();
        for (String value : values) {
            String username = required(value, "username", 256);
            unique.putIfAbsent(canonical(username, "username", 256), username);
        }
        return new ArrayList<>(unique.values());
    }

    private static String required(String value, String label, int maxLength) {
        String text = value == null ? "" : value.trim();
        if (text.isBlank() || text.length() > maxLength || text.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.badRequest("BAD_" + label.toUpperCase(Locale.ROOT).replace(' ', '_'),
                    label + " must be 1-" + maxLength + " characters and contain no control characters");
        }
        return text;
    }

    private static String canonical(String value, String label, int maxLength) {
        return required(value, label, maxLength).toLowerCase(Locale.ROOT);
    }
}
