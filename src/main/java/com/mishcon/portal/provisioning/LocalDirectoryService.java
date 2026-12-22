package com.mishcon.portal.provisioning;

import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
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

    @Transactional(readOnly = true)
    public List<GroupView> groups(String query) {
        String filter = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        return groups.findAllByOrderByCanonicalNameAsc().stream()
                .filter(g -> filter.isEmpty() || g.canonicalName.contains(filter))
                .map(this::view)
                .toList();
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
        if (memberships.findByGroupCanonicalNameAndUserCanonicalName(group.canonicalName, userKey).isPresent()) {
            throw ApiException.conflict("ALREADY_MEMBER", username + " is already a member of " + group.name);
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
