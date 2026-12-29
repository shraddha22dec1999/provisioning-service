package com.mishcon.portal.provisioning;

import com.mishcon.portal.common.ProductAccessGroups;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/**
 * The external connectors are development simulations. Directory operations use the local
 * directory simulator and do not call Active Directory.
 */
@Configuration
class Connectors {
    private static final Logger log = LoggerFactory.getLogger(Connectors.class);

    private static Connector simulated(String name, String... capabilityWords) {
        return new Connector() {
            public String name() { return name; }

            public boolean supports(String capability) {
                String c = capability.toLowerCase();
                for (String w : capabilityWords) {
                    if (c.contains(w)) return true;
                }
                return false;
            }

            public String grant(GrantRequest r) {
                String target = r.targetUser() == null ? r.requester() : r.targetUser();
                log.info("[{}] SIMULATE {} / {} for {}", name, r.capability(), r.option(), target);
                String details = r.details().entrySet().stream()
                        .map(entry -> entry.getKey() + "=" + entry.getValue())
                        .collect(java.util.stream.Collectors.joining(", "));
                return "Simulated " + r.option() + " for " + target + " (" + name
                        + (details.isBlank() ? "" : "; " + details) + "). No external system was changed.";
            }

            public String revoke(GrantRequest r) {
                String target = r.targetUser() == null ? r.requester() : r.targetUser();
                log.info("[{}] SIMULATE REVOKE {} / {} from {}", name, r.capability(), r.option(), target);
                return "Simulated revocation of " + r.option() + " from " + target + " (" + name
                        + "). No external system was changed.";
            }
        };
    }

    @Bean @Order(1)
    Connector github() { return simulated("github", "repository", "github"); }

    @Bean @Order(2)
    Connector atlassian() { return simulated("atlassian", "jira", "confluence"); }

    @Bean @Order(0)
    Connector directory(LocalDirectoryService directory) {
        return new Connector() {
            public String name() { return "directory-local"; }

            public boolean supports(String capability) {
                String c = capability.toLowerCase(Locale.ROOT);
                return c.contains("repository") || c.contains("confluence space access")
                        || c.contains("jira project access") || c.contains("ad group") || c.contains("joiner") || c.contains("member")
                        || c.contains("leaver journey");
            }

            public String grant(GrantRequest r) {
                if (r.capability().equalsIgnoreCase("Joiner journey")) {
                    log.info("[directory-local] START JOINER {} for {}", r.option(), r.requester());
                    return "Started joiner onboarding for " + r.requester()
                            + " in the local lifecycle simulator";
                }
                if (r.capability().equalsIgnoreCase("Leaver journey")) {
                    log.info("[directory-local] SCHEDULE LEAVER {} for {}", r.option(), r.requester());
                    return "Scheduled removal of all access for " + r.requester()
                            + " on " + r.expiresAt() + " in the local lifecycle simulator";
                }
                if (r.capability().equalsIgnoreCase("Create an AD group")) {
                    if (r.option().equalsIgnoreCase("Change group owner")) {
                        directory.changeOwner(r);
                        return "Changed owner of " + r.directoryGroupName() + " in the local directory simulator";
                    }
                    directory.createGroup(r);
                    return "Created " + r.directoryGroupName() + " in the local directory simulator";
                }
                if (r.capability().equalsIgnoreCase("Add member to AD group")) {
                    if (r.option().equalsIgnoreCase("Remove a member")) {
                        directory.removeMember(r);
                        return "Removed " + r.directoryTargetUser() + " from " + r.directoryGroupName()
                                + " in the local directory simulator";
                    }
                    directory.addMember(r, ProvisioningService.expiry(r, Instant.now()));
                    return "Added " + r.directoryTargetUser() + " to " + r.directoryGroupName()
                            + " in the local directory simulator";
                }
                List<String> productGroups = ProductAccessGroups.groupsForRequest(r.capability(), r.option(), r.details());
                if (!productGroups.isEmpty()) {
                    directory.addToGroups(r, productGroups, ProvisioningService.expiry(r, Instant.now()));
                    return "Granted " + r.option() + " to " + r.forGroup(null).directoryTargetUser() + " for "
                            + resource(r) + " in the local AD/Entra simulator";
                }
                log.info("[directory-local] Simulated joiner action {} for {}", r.option(), r.requester());
                return "Simulated joiner action " + r.option() + " for " + r.requester();
            }

            public String revoke(GrantRequest r) {
                if (r.capability().equalsIgnoreCase("Leaver journey")) {
                    log.info("[directory-local] AD-HOC REVOKE leaver for {}", r.requester());
                    return "Removed all access for " + r.requester()
                            + " in the local lifecycle simulator";
                }
                if (r.capability().equalsIgnoreCase("Add member to AD group")) {
                    directory.removeMemberIfPresent(r);
                    return "Removed " + r.directoryTargetUser() + " from " + r.directoryGroupName()
                            + " in the local directory simulator";
                }
                List<String> productGroups = ProductAccessGroups.groupsForRequest(r.capability(), r.option(), r.details());
                if (!productGroups.isEmpty()) {
                    productGroups.forEach(group -> directory.removeMemberIfPresent(r.forGroup(group)));
                    return "Removed " + r.option() + " from " + r.forGroup(null).directoryTargetUser() + " for "
                            + resource(r) + " in the local AD/Entra simulator";
                }
                log.info("[directory-local] REVOKE {} / {} from {}", r.capability(), r.option(), r.requester());
                return "Revoked " + r.option() + " from " + r.requester() + " (directory-local)";
            }
        };
    }

    @Bean @Order(4)
    Connector cloud() { return simulated("cloud", "cloud", "environment", "resource group"); }

    /** Takes anything the others do not. Keep it last. */
    @Bean @Order(Ordered.LOWEST_PRECEDENCE)
    Connector generic() { return simulated("generic", ""); }

    /** What a Product access request is for: the repositories, space or project. */
    private static String resource(GrantRequest r) {
        return r.details().getOrDefault("repository",
                r.details().getOrDefault("spaceName", r.details().getOrDefault("projectName", "Product")));
    }
}
