package com.mishcon.portal.provisioning;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Local demo: the directory groups the joiner plans in OPA add people to, with today's members.
 * A group that requires a KT holds back a joiner's membership until that KT is complete; the
 * current members are recorded as having done it. Groups that already exist are left alone.
 */
@Component
@ConditionalOnProperty(prefix = "portal.demo-data", name = "enabled", havingValue = "true")
class DemoDirectoryData implements CommandLineRunner {
    record Seed(String name, String description, String owner, String requiredKt, List<String> members) {}

    static final List<Seed> GROUPS = List.of(
            new Seed("All-Staff", "Everyone in the firm", "rahul", null, List.of(
                    "amit", "manpreet", "shraddha", "aman", "deepesh", "shreya", "rajiv", "nisha", "hr", "kavya",
                    "vikram", "neha", "priya", "rohan", "sanjay", "arjun", "meera", "rahul", "karan", "divya")),
            new Seed("Product-Engineers", "Product engineering team", "manpreet", "Secure coding",
                    List.of("shraddha", "aman", "deepesh", "shreya")),
            new Seed("Finance-Users", "Finance systems users", "neha", "Financial controls",
                    List.of("neha", "priya", "rohan")),
            new Seed("Cloud-Operators", "Cloud platform operators", "sanjay", "Cloud security basics",
                    List.of("sanjay", "arjun", "meera")),
            new Seed("Infra-Operators", "Infrastructure operators", "rahul", "Change management",
                    List.of("rahul", "karan", "divya")));

    private final DirectoryGroupRepository groups;
    private final DirectoryMembershipRepository memberships;
    private final DirectoryKnowledgeTransferRepository knowledgeTransfers;

    DemoDirectoryData(DirectoryGroupRepository groups, DirectoryMembershipRepository memberships,
                      DirectoryKnowledgeTransferRepository knowledgeTransfers) {
        this.groups = groups;
        this.memberships = memberships;
        this.knowledgeTransfers = knowledgeTransfers;
    }

    @Override
    @Transactional
    public void run(String... args) {
        for (Seed seed : GROUPS) {
            String key = seed.name().toLowerCase(Locale.ROOT);
            if (groups.findByCanonicalName(key).isPresent()) continue;
            DirectoryGroup group = new DirectoryGroup();
            group.name = seed.name();
            group.canonicalName = key;
            group.description = seed.description();
            group.ownerUsername = seed.owner();
            group.ownerCanonicalName = seed.owner();
            group.requiredKts = seed.requiredKt() == null ? new ArrayList<>() : new ArrayList<>(List.of(seed.requiredKt()));
            groups.save(group);
            for (String user : seed.members()) {
                DirectoryMembership m = new DirectoryMembership();
                m.groupName = group.name;
                m.groupCanonicalName = key;
                m.username = user;
                m.userCanonicalName = user;
                memberships.save(m);
                if (seed.requiredKt() != null) completedKt(user, seed.requiredKt());
            }
        }
    }

    private void completedKt(String user, String kt) {
        String ktKey = kt.toLowerCase(Locale.ROOT);
        if (knowledgeTransfers.findByUserCanonicalNameAndKtCanonicalName(user, ktKey).isPresent()) return;
        DirectoryKnowledgeTransfer record = new DirectoryKnowledgeTransfer();
        record.username = user;
        record.userCanonicalName = user;
        record.ktName = kt;
        record.ktCanonicalName = ktKey;
        record.completed = true;
        record.evidence = "Completed before the portal (demo data)";
        record.updatedBy = "provisioner";
        record.updatedAt = Instant.now();
        knowledgeTransfers.save(record);
    }
}
