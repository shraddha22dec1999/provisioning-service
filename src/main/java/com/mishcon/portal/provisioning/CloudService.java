package com.mishcon.portal.provisioning;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.CloudCatalogue;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Local cloud simulator: carries out the Cloud &amp; Infrastructure cards on its own tables and the
 * local directory. It never connects to or changes a real cloud account.
 */
@Service
@Order(-1)
public class CloudService implements Connector {
    static final String NAME = "cloud-local";

    private final CloudEnvironmentRepository environments;
    private final CloudResourceGroupRepository resourceGroups;
    private final LocalDirectoryService directory;
    private final JobRepository jobs;
    private final ObjectMapper json;

    public CloudService(CloudEnvironmentRepository environments, CloudResourceGroupRepository resourceGroups,
                        LocalDirectoryService directory, JobRepository jobs, ObjectMapper json) {
        this.environments = environments;
        this.resourceGroups = resourceGroups;
        this.directory = directory;
        this.jobs = jobs;
        this.json = json;
    }

    public record EnvironmentView(String name, String account, String application, String region, String size,
                                  String requestedBy, String requestId, Instant expiresAt) {}
    public record ResourceGroupView(String name, String account, String region, String application, String costCentre,
                                    int monthlyBudget, String requestedBy, String requestId) {}
    public record CloudView(List<EnvironmentView> environments, List<ResourceGroupView> resourceGroups) {}

    @Transactional(readOnly = true)
    public CloudView view() {
        return new CloudView(
                environments.findAllByOrderByNameAsc().stream().map(e -> new EnvironmentView(e.name, e.account,
                        e.application, e.region, e.size, e.requestedBy, e.requestId, e.expiresAt)).toList(),
                resourceGroups.findAllByOrderByNameAsc().stream().map(g -> new ResourceGroupView(g.name, g.account,
                        g.region, g.application, g.costCentre, g.monthlyBudget, g.requestedBy, g.requestId)).toList());
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void ensureGroups() {
        for (String account : CloudCatalogue.ACCOUNTS) {
            for (String role : CloudCatalogue.ROLES) {
                directory.ensureGroup(CloudCatalogue.group(account, role), role + " role in the " + account + " cloud account");
            }
        }
    }

    /**
     * Can this be done now? Asked when a request is raised, so people hear about a taken name or a
     * missing environment straight away, and again when it is carried out, because things may have changed.
     */
    @Transactional(readOnly = true, noRollbackFor = ApiException.class)
    public void check(String capability, String option, String person, Map<String, String> details) {
        switch (capability) {
            case CloudCatalogue.PROVISION -> checkEnvironment(option, details);
            case CloudCatalogue.RESOURCE_GROUP -> {
                String name = details.get("resourceGroupName");
                if (option.equals(CloudCatalogue.CREATE_GROUP)) {
                    if (resourceGroups.existsById(name)) {
                        throw ApiException.conflict("NAME_TAKEN", "A resource group called " + name + " already exists");
                    }
                } else {
                    resourceGroup(name);
                }
            }
            default -> {
                String account = details.get("account");
                List<String> held = rolesHeld(person, account);
                String group = CloudCatalogue.groupFor(capability, option, details);
                if (group != null && held.contains(group)) {
                    throw ApiException.conflict("ALREADY_HAS_ROLE",
                            person + " already has this role in the " + account + " account");
                }
                boolean needsRole = option.equals(CloudCatalogue.REVOKE_ACCESS) || option.equals(CloudCatalogue.CHANGE_ROLE);
                if (needsRole && held.isEmpty()) {
                    throw ApiException.conflict("NO_ROLE", person + " has no role in the " + account + " account");
                }
            }
        }
    }

    private void checkEnvironment(String option, Map<String, String> details) {
        String name = details.get("environmentName");
        if (option.equals(CloudCatalogue.DECOMMISSION)) {
            environment(name);
        } else if (option.equals(CloudCatalogue.RESIZE)) {
            CloudEnvironment e = environment(name);
            String size = details.get("size");
            boolean extend = !details.get("extendBy").equals(CloudCatalogue.KEEP_END);
            if (extend && e.expiresAt == null) {
                throw ApiException.badRequest("NO_END_DATE", name + " has no end date, so it cannot be extended");
            }
            if (!extend && (size.equals(CloudCatalogue.KEEP_SIZE) || size.equals(e.size))) {
                throw ApiException.badRequest("NOTHING_TO_CHANGE", "Choose a different size or a later end date for " + name);
            }
        } else if (environments.existsById(name)) {
            throw ApiException.conflict("NAME_TAKEN", "An environment called " + name + " already exists");
        }
    }

    // ---- Connector ------------------------------------------------------------------

    @Override
    public String name() { return NAME; }

    @Override
    public boolean supports(String capability) { return false; }

    /** Requests raised before the cards asked for details stay with the logging connector. */
    @Override
    public boolean supports(GrantRequest r) {
        return CloudCatalogue.handles(r.catalogueId(), r.capability()) && !r.details().isEmpty();
    }

    @Override
    @Transactional(noRollbackFor = ApiException.class)
    public List<FollowUp> prepare(GrantRequest r) {
        String person = person(r);
        check(r.capability(), r.option(), person, r.details());
        return switch (r.option()) {
            case CloudCatalogue.RESIZE -> {
                String extendBy = r.details().get("extendBy");
                CloudEnvironment e = environment(r.details().get("environmentName"));
                yield extendBy.equals(CloudCatalogue.KEEP_END) ? List.of() : List.of(new FollowUp(e.requestId,
                        e.expiresAt.plus(Integer.parseInt(extendBy.replace(" days", "")), ChronoUnit.DAYS)));
            }
            case CloudCatalogue.DECOMMISSION ->
                    List.of(FollowUp.end(environment(r.details().get("environmentName")).requestId));
            case CloudCatalogue.DELETE_GROUP ->
                    List.of(FollowUp.end(resourceGroup(r.details().get("resourceGroupName")).requestId));
            default -> CloudCatalogue.isAccess(r.capability()) ? replacedGrants(r, person) : List.of();
        };
    }

    /**
     * Earlier grants this one takes over. Revoking or changing ends every role in the account. A new
     * grant ends an expired one for the same group, which would otherwise remove the new access when
     * the hourly clean-up reaches it.
     */
    private List<FollowUp> replacedGrants(GrantRequest r, String person) {
        boolean all = r.option().equals(CloudCatalogue.REVOKE_ACCESS) || r.option().equals(CloudCatalogue.CHANGE_ROLE);
        String group = CloudCatalogue.groupFor(r.capability(), r.option(), r.details());
        List<FollowUp> replaced = new ArrayList<>();
        for (Job job : jobs.findByRequesterAndStatus(person, Job.Status.SUCCEEDED)) {
            if (!NAME.equals(job.connector)) continue;
            GrantRequest earlier = read(job);
            String held = CloudCatalogue.groupFor(earlier.capability(), earlier.option(), earlier.details());
            if (held != null && (all ? r.details().get("account").equals(earlier.details().get("account"))
                    : held.equals(group))) {
                replaced.add(FollowUp.end(job.requestId));
            }
        }
        return replaced;
    }

    @Override
    @Transactional(noRollbackFor = ApiException.class)
    public String grant(GrantRequest r) {
        Map<String, String> d = r.details();
        return switch (r.capability()) {
            case CloudCatalogue.PROVISION -> grantEnvironment(r, d);
            case CloudCatalogue.RESOURCE_GROUP -> grantResourceGroup(r, d);
            default -> grantAccess(r, d);
        } + " in the local cloud simulator. No real cloud account was changed.";
    }

    private String grantEnvironment(GrantRequest r, Map<String, String> d) {
        String name = d.get("environmentName");
        switch (r.option()) {
            case CloudCatalogue.DECOMMISSION -> {
                environments.findById(name).ifPresent(environments::delete);
                return "Decommissioned environment " + name;
            }
            case CloudCatalogue.RESIZE -> {
                CloudEnvironment e = environment(name);
                if (!d.get("size").equals(CloudCatalogue.KEEP_SIZE)) e.size = d.get("size");
                environments.save(e);
                return "Updated environment " + name + ": size " + e.size
                        + (e.expiresAt == null ? "" : ", ends " + e.expiresAt.truncatedTo(ChronoUnit.SECONDS));
            }
            default -> {
                CloudEnvironment e = new CloudEnvironment(name);
                e.account = switch (r.option()) {
                    case CloudCatalogue.CREATE_DEV -> "Development";
                    case CloudCatalogue.CREATE_TEST -> "Test";
                    case CloudCatalogue.CREATE_PROD -> "Production";
                    default -> throw ApiException.badRequest("BAD_OPTION", "Unknown option " + r.option());
                };
                e.application = d.get("application");
                e.region = d.get("region");
                e.size = d.get("size");
                e.requestedBy = r.requester();
                e.requestId = r.requestId();
                e.expiresAt = ProvisioningService.expiry(r, Instant.now());
                environments.save(e);
                return "Created " + e.size.toLowerCase() + " environment " + name + " in the " + e.account + " account";
            }
        }
    }

    private String grantResourceGroup(GrantRequest r, Map<String, String> d) {
        String name = d.get("resourceGroupName");
        if (r.option().equals(CloudCatalogue.DELETE_GROUP)) {
            resourceGroups.findById(name).ifPresent(resourceGroups::delete);
            return "Deleted resource group " + name;
        }
        boolean create = r.option().equals(CloudCatalogue.CREATE_GROUP);
        CloudResourceGroup g = create ? new CloudResourceGroup(name) : resourceGroup(name);
        if (create) {
            g.account = d.get("account");
            g.region = d.get("region");
            g.requestedBy = r.requester();
            g.requestId = r.requestId();
        }
        g.application = d.get("application");
        g.costCentre = d.get("costCentre");
        g.monthlyBudget = Integer.parseInt(d.get("monthlyBudget"));
        resourceGroups.save(g);
        return (create ? "Created" : "Updated tags and budget of") + " resource group " + name;
    }

    private String grantAccess(GrantRequest r, Map<String, String> d) {
        String person = person(r);
        String account = d.get("account");
        String group = CloudCatalogue.groupFor(r.capability(), r.option(), d);
        boolean change = r.option().equals(CloudCatalogue.CHANGE_ROLE);
        if (change || group == null) {
            // Ending the earlier grants removed their groups; this also covers members added by hand.
            rolesHeld(person, account).forEach(held -> directory.removeMemberIfPresent(member(r, held)));
            if (group == null) return "Removed every role " + person + " had in the " + account + " account";
        }
        directory.addMember(member(r, group), ProvisioningService.expiry(r, Instant.now()));
        return (change ? "Changed the role of " + person + " to " : "Added " + person + " to ") + group;
    }

    @Override
    @Transactional(noRollbackFor = ApiException.class)
    public String revoke(GrantRequest r) {
        String group = CloudCatalogue.groupFor(r.capability(), r.option(), r.details());
        if (group != null) {
            directory.removeMemberIfPresent(member(r, group));
            return "Removed " + person(r) + " from " + group + " in the local cloud simulator";
        }
        if (!CloudCatalogue.isOneOff(r.catalogueId(), r.capability(), r.option())) {
            // Only what this request created: the name may have been used again since.
            if (r.capability().equals(CloudCatalogue.PROVISION)) {
                String name = r.details().get("environmentName");
                environments.findById(name).filter(e -> r.requestId().equals(e.requestId)).ifPresent(environments::delete);
                return "Decommissioned environment " + name + " in the local cloud simulator";
            }
            String name = r.details().get("resourceGroupName");
            resourceGroups.findById(name).filter(g -> r.requestId().equals(g.requestId)).ifPresent(resourceGroups::delete);
            return "Deleted resource group " + name + " in the local cloud simulator";
        }
        return "Nothing to take back for " + r.option();
    }

    @Override
    @Transactional
    public void extended(GrantRequest r, Instant expiresAt) {
        environments.findById(r.details().getOrDefault("environmentName", "")).ifPresent(e -> {
            e.expiresAt = expiresAt;
            environments.save(e);
        });
    }

    /** Environments and resource groups belong to the team, so they outlive the person who asked for them. */
    @Override
    public boolean endsWhenPersonLeaves(String capability) {
        return CloudCatalogue.isAccess(capability);
    }

    // ---- helpers --------------------------------------------------------------------

    private List<String> rolesHeld(String person, String account) {
        return CloudCatalogue.ROLES.stream().map(role -> CloudCatalogue.group(account, role))
                .filter(group -> directory.isMember(group, person)).toList();
    }

    private static String person(GrantRequest r) {
        return r.targetUser() == null || r.targetUser().isBlank() ? r.requester() : r.targetUser();
    }

    private static GrantRequest member(GrantRequest r, String group) {
        return new GrantRequest(r.requestId(), r.catalogueId(), r.capability(), r.option(), r.requester(), r.permanent(),
                r.months(), r.days(), null, null, null, null, group, null, person(r), null, r.expiresAt(), null,
                r.targetUser(), r.details());
    }

    private CloudEnvironment environment(String name) {
        return environments.findById(name).orElseThrow(() -> ApiException.notFound("Environment " + name));
    }

    private CloudResourceGroup resourceGroup(String name) {
        return resourceGroups.findById(name).orElseThrow(() -> ApiException.notFound("Resource group " + name));
    }

    private GrantRequest read(Job job) {
        try {
            return json.readValue(job.requestJson, GrantRequest.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
