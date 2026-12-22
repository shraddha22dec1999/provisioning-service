package com.mishcon.portal.provisioning;

import java.time.Instant;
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
                log.info("[{}] GRANT {} / {} to {}", name, r.capability(), r.option(), r.requester());
                return "Granted " + r.option() + " to " + r.requester() + " (" + name + ")";
            }

            public String revoke(GrantRequest r) {
                log.info("[{}] REVOKE {} / {} from {}", name, r.capability(), r.option(), r.requester());
                return "Revoked " + r.option() + " from " + r.requester() + " (" + name + ")";
            }
        };
    }

    @Bean @Order(1)
    Connector github() { return simulated("github", "repository", "github"); }

    @Bean @Order(2)
    Connector atlassian() { return simulated("atlassian", "jira", "confluence"); }

    @Bean @Order(3)
    Connector directory(LocalDirectoryService directory) {
        return new Connector() {
            public String name() { return "directory-local"; }

            public boolean supports(String capability) {
                String c = capability.toLowerCase(Locale.ROOT);
                return c.contains("ad group") || c.contains("member");
            }

            public String grant(GrantRequest r) {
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
                log.info("[directory-local] {} / {} for {}", r.capability(), r.option(), r.requester());
                return "Recorded " + r.option() + " for " + r.requester() + " in the local directory simulator";
            }

            public String revoke(GrantRequest r) {
                if (r.capability().equalsIgnoreCase("Add member to AD group")) {
                    directory.removeMember(r);
                    return "Removed " + r.directoryTargetUser() + " from " + r.directoryGroupName()
                            + " in the local directory simulator";
                }
                log.info("[directory-local] REVOKE {} / {} from {}", r.capability(), r.option(), r.requester());
                return "Revoked " + r.option() + " from " + r.requester() + " (directory-local)";
            }
        };
    }

    /**
     * Joiner and leaver journeys. Granting one schedules its KTs (onboarding for a joiner, handover
     * for a leaver). A leaver's access removal is done by ProvisioningService, not here.
     */
    @Bean @Order(3)
    Connector lifecycle(JourneyPlanner planner) {
        return new Connector() {
            public String name() { return "lifecycle"; }

            public boolean supports(String capability) {
                return capability.equalsIgnoreCase(JourneyPlanner.JOINER) || capability.equalsIgnoreCase(JourneyPlanner.LEAVER);
            }

            public String grant(GrantRequest r) {
                return r.capability().equalsIgnoreCase(JourneyPlanner.JOINER) ? planner.startJoiner(r) : planner.startLeaver(r);
            }

            public String revoke(GrantRequest r) {
                return "Closed " + r.capability().toLowerCase(Locale.ROOT) + " for " + r.requester();
            }
        };
    }

    @Bean @Order(4)
    Connector cloud() { return simulated("cloud", "cloud", "environment", "resource group"); }

    /** Takes anything the others do not. Keep it last. */
    @Bean @Order(Ordered.LOWEST_PRECEDENCE)
    Connector generic() { return simulated("generic", ""); }
}
