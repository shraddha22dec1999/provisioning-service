package com.mishcon.portal.provisioning;

import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.events.PersonChange;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import com.mishcon.portal.common.events.ProvisioningRequested;
import com.mishcon.portal.common.events.Topics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProvisioningService {
    private static final Logger log = LoggerFactory.getLogger(ProvisioningService.class);

    private final JobRepository jobs;
    private final List<Connector> connectors;
    private final OpaClient opa;
    private final EventPublisher events;
    private final ObjectMapper json;
    private final LocalDirectoryService directory;

    public ProvisioningService(JobRepository jobs, List<Connector> connectors, OpaClient opa, EventPublisher events,
                               ObjectMapper json, LocalDirectoryService directory) {
        this.jobs = jobs;
        this.connectors = connectors;
        this.opa = opa;
        this.events = events;
        this.json = json;
        this.directory = directory;
    }

    /** Picks the first connector that supports the capability. The generic one is last and takes anything. */
    Connector connectorFor(String capability) {
        return connectors.stream().filter(c -> c.supports(capability)).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "NO_CONNECTOR", "No connector for " + capability));
    }

    Connector connectorFor(GrantRequest r) {
        return connectors.stream().filter(c -> c.supports(r)).findFirst()
                .orElseGet(() -> connectorFor(r.capability()));
    }

    static Instant expiry(GrantRequest r, Instant from) {
        if (r.expiresAt() != null) return r.expiresAt();
        if (r.permanent()) return null;
        return from.atZone(ZoneOffset.UTC).plusMonths(r.months()).plusDays(r.days()).toInstant();
    }

    /**
     * Handles a {@link ProvisioningRequested} event. Idempotent per request: when a job already
     * exists (the request service re-sent the event, or Kafka redelivered it) the latest outcome is
     * published again instead of granting twice.
     */
    @Transactional
    public Job onRequested(ProvisioningRequested e) {
        List<Job> existing = jobs.findByRequestIdOrderByIdDesc(e.requestId());
        if (!existing.isEmpty()) {
            Job latest = existing.get(0);
            log.info("{} already provisioned (job {}, {}); re-publishing the result", e.requestId(), latest.id, latest.status);
            publishCompleted(latest);
            return latest;
        }
        return grant(new GrantRequest(e.requestId(), e.catalogueId(), e.capability(), e.option(), e.requester(),
                e.permanent(), e.months(), e.days(), e.cmdbCiId(), e.freshserviceServiceItemId(),
                e.opaPath(), e.opaValue(), e.directoryGroupName(),
                e.directoryGroupDescription(), e.directoryTargetUser(), e.directoryRequiredKts(), e.expiresAt(),
                e.person(), e.targetUser(), e.details()));
    }

    @Transactional
    public Job grant(GrantRequest r) {
        Job j = new Job();
        j.requestId = r.requestId();
        j.capability = r.capability();
        j.optionName = r.option();
        // The person who holds the access, so that offboarding them (not whoever asked) revokes it.
        j.requester = r.targetUser() == null || r.targetUser().isBlank() ? r.requester() : r.targetUser();
        try {
            j.requestJson = json.writeValueAsString(r);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        try {
            if (r.person() != null && r.person().action() == PersonChange.Action.JOIN) {
                j.connector = "directory";
                j.requester = r.person().id();
                j.message = join(r);
            } else if (r.person() != null) {
                j.connector = "portal";
                j.message = leave(r);
            } else if (r.opaPath() != null && !r.opaPath().isBlank()) {
                opa.putData(r.opaPath(), r.opaValue());
                j.connector = "opa";
                j.message = "Published " + r.opaPath() + " to OPA";
            } else {
                Connector c = connectorFor(r);
                j.connector = c.name();
                c.prepare(r).forEach(this::apply);
                j.message = c.grant(r);
                j.expiresAt = expiry(r, Instant.now());
            }
            j.status = Job.Status.SUCCEEDED;
        } catch (RuntimeException e) {
            log.warn("Provisioning failed for {}: {}", r.requestId(), e.getMessage());
            j.status = Job.Status.FAILED;
            j.message = e.getMessage();
        }
        Job saved = jobs.save(j);
        String capability = r.capability().toLowerCase(Locale.ROOT);
        boolean directoryAction = r.person() == null && (capability.contains("ad group") || capability.contains("member")
                || capability.contains("joiner journey") || capability.contains("leaver journey"));
        boolean succeeded = saved.status == Job.Status.SUCCEEDED;
        events.audit("provisioner", directoryAction
                        ? "directory.action." + (succeeded ? "completed" : "failed")
                        : auditAction(r, saved),
                r.requestId(), saved.message);
        // request-service tells the people concerned when a joiner or leaver change is done.
        if (r.person() == null || !succeeded) {
            String subject = directoryAction
                    ? "Directory change " + (succeeded ? "completed" : "failed")
                    : "Access " + (succeeded ? "granted" : "failed");
            events.notify(r.requester(), subject, r.requestId() + ": " + saved.message);
            if (r.targetUser() != null && !r.targetUser().equals(r.requester())) {
                events.notify(r.targetUser(), subject, r.requestId() + ": " + saved.message);
            }
        }
        publishCompleted(saved);
        return saved;
    }

    /** Ends or extends an earlier grant that this one takes over. */
    private void apply(Connector.FollowUp f) {
        Job earlier = jobs.findByRequestIdOrderByIdDesc(f.requestId()).stream()
                .filter(x -> x.status == Job.Status.SUCCEEDED).findFirst().orElse(null);
        if (earlier == null) return;
        if (f.expiresAt() == null) {
            revoke(f.requestId());
            return;
        }
        try {
            GrantRequest r = json.readValue(earlier.requestJson, GrantRequest.class);
            connectorFor(r).extended(r, f.expiresAt());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        earlier.expiresAt = f.expiresAt();
        publishCompleted(jobs.save(earlier));
    }

    @Transactional
    public Job retry(long jobId) {
        Job old = jobs.findById(jobId).orElseThrow(() -> ApiException.notFound("Job"));
        if (old.status != Job.Status.FAILED) {
            throw ApiException.conflict("NOT_FAILED", "Only a failed job can be retried");
        }
        try {
            return grant(json.readValue(old.requestJson, GrantRequest.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    public Job revoke(String requestId) {
        Job j = jobs.findByRequestIdOrderByIdDesc(requestId).stream()
                .filter(x -> x.status == Job.Status.SUCCEEDED).findFirst()
                .orElseThrow(() -> ApiException.notFound("Active grant for " + requestId));
        try {
            GrantRequest r = json.readValue(j.requestJson, GrantRequest.class);
            if (r.person() != null && r.person().action() == PersonChange.Action.LEAVE) {
                throw ApiException.conflict("NOT_REVOCABLE", "A leaver change cannot be revoked");
            }
            if (r.person() != null) {
                r = r.forUser(r.person().id(), BASELINE);
            }
            j.message = connectorFor(r).revoke(r);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        j.status = Job.Status.REVOKED;
        events.audit("provisioner", "access.revoked", requestId, j.message);
        events.notify(j.requester, "Access removed", requestId + ": " + j.message);
        Job saved = jobs.save(j);
        publishCompleted(saved);
        return saved;
    }

    /** access.granted or access.failed; person.onboarded or person.offboarded for joiners and leavers. */
    static String auditAction(GrantRequest r, Job j) {
        if (j.status == Job.Status.SUCCEEDED && r.person() != null) {
            return r.person().action() == PersonChange.Action.JOIN ? "person.onboarded" : "person.offboarded";
        }
        return "access." + (j.status == Job.Status.SUCCEEDED ? "granted" : "failed");
    }

    static final String PRODUCT_TEAM = "app_engg";
    static final String BASELINE = "accounts and mailbox, baseline groups and MFA";

    /**
     * A joiner: add them to the portal people and to their team (so they can sign in), then
     * give them the baseline access. Safe to run again.
     */
    private String join(GrantRequest r) {
        PersonChange p = r.person();
        Map<String, Object> person = new LinkedHashMap<>();
        person.put("name", p.name());
        person.put("title", p.title());
        person.put("team", p.team());
        person.put("joined", String.valueOf(p.effectiveDate()));
        opa.putData("people/" + p.id(), person);
        List<String> members = new ArrayList<>(strings(opa.getData("teams/" + p.team() + "/members")));
        if (!members.contains(p.id())) {
            members.add(p.id());
            opa.putData("teams/" + p.team() + "/members", members);
        }
        if (PRODUCT_TEAM.equals(p.team())) {
            directory.addProductBaselineMembership(p.id());
        }
        String granted = connectorFor(r.capability()).grant(r.forUser(p.id(), BASELINE));
        return "Onboarded " + p.name() + " (" + p.id() + ") to team " + p.team() + ". " + granted;
    }

    /**
     * A leaver: mark them as left (they can no longer sign in, raise or approve requests), take
     * them off every team, then revoke every access grant they hold. Safe to run again.
     */
    @SuppressWarnings("unchecked")
    private String leave(GrantRequest r) {
        PersonChange p = r.person();
        List<String> leavers = new ArrayList<>(strings(opa.getData("platform/leavers")));
        if (!leavers.contains(p.id())) {
            leavers.add(p.id());
            opa.putData("platform/leavers", leavers);
        }
        opa.putData("people/" + p.id() + "/left", String.valueOf(p.effectiveDate()));
        List<String> removedFrom = new ArrayList<>();
        Object teams = opa.getData("teams");
        if (teams instanceof Map<?, ?> all) {
            for (Map.Entry<String, Object> t : ((Map<String, Object>) all).entrySet()) {
                Object m = t.getValue() instanceof Map<?, ?> team ? team.get("members") : null;
                List<String> members = new ArrayList<>(strings(m));
                if (members.remove(p.id())) {
                    opa.putData("teams/" + t.getKey() + "/members", members);
                    removedFrom.add(t.getKey());
                }
            }
        }
        int revoked = 0;
        int kept = 0;
        for (Job held : jobs.findByRequesterAndStatus(p.id(), Job.Status.SUCCEEDED)) {
            if ("opa".equals(held.connector) || "portal".equals(held.connector)) continue;
            if (connectors.stream().anyMatch(c -> c.name().equals(held.connector) && !c.endsWhenPersonLeaves(held.capability))) {
                kept++;
                continue;
            }
            revoke(held.requestId);
            revoked++;
        }
        directory.removeAllMemberships(p.id());
        return "Offboarded " + p.name() + " (" + p.id() + "): marked as left, removed from "
                + (removedFrom.isEmpty() ? "no team" : "team " + String.join(", ", removedFrom)) + ", "
                + revoked + " access grant(s) revoked"
                + (kept == 0 ? "" : ", " + kept + " request(s) for shared cloud resources kept for their team");
    }

    private static List<String> strings(Object o) {
        return o instanceof Collection<?> c ? c.stream().map(String::valueOf).toList() : List.of();
    }

    /** Tells the request service how a job ended. Sent after the job is committed. */
    private void publishCompleted(Job j) {
        events.publish(Topics.PROVISIONING_COMPLETED, j.requestId, new ProvisioningCompleted(EventPublisher.newId(),
                Instant.now(), j.requestId, j.id, ProvisioningCompleted.Status.valueOf(j.status.name()), j.message, j.expiresAt));
    }

    /**
     * Every 5 minutes: everyone on the Product team holds the baseline read groups, however they
     * joined (portal request, people register or seed data), and people who have left hold none.
     */
    @Scheduled(fixedDelay = 300_000, initialDelay = 10_000)
    public void syncProductBaseline() {
        try {
            List<String> leavers = strings(opa.getData("platform/leavers"));
            directory.ensureProductGroups();
            strings(opa.getData("teams/" + PRODUCT_TEAM + "/members")).stream()
                    .filter(member -> !leavers.contains(member))
                    .forEach(directory::addProductBaselineMembership);
            leavers.forEach(directory::removeAllMemberships);
        } catch (RuntimeException e) {
            log.warn("Product baseline access not synced, will try again: {}", e.getMessage());
        }
    }

    /** Every hour: take away access whose end date has passed. */
    @Scheduled(cron = "0 0 * * * *")
    @Transactional
    public void revokeExpired() {
        for (Job j : jobs.findByStatusAndExpiresAtBefore(Job.Status.SUCCEEDED, Instant.now().truncatedTo(ChronoUnit.SECONDS))) {
            log.info("Expiring {}", j.requestId);
            revoke(j.requestId);
        }
    }

    public List<Job> forRequest(String requestId) {
        return jobs.findByRequestIdOrderByIdDesc(requestId);
    }
}
