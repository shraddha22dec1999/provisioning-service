package com.mishcon.portal.provisioning;

import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import com.mishcon.portal.common.events.ProvisioningRequested;
import com.mishcon.portal.common.events.Topics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProvisioningService {
    private static final Logger log = LoggerFactory.getLogger(ProvisioningService.class);

    static final String LEAVER_JOURNEY = "Leaver journey";
    /** Message prefix of a membership that is waiting for the person's KTs. */
    static final String WAITING_FOR_KTS = "Waiting for knowledge transfers. ";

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
                e.backupOwner(), e.journeyDate()));
    }

    @Transactional
    public Job grant(GrantRequest r) {
        Job j = new Job();
        j.requestId = r.requestId();
        j.capability = r.capability();
        j.optionName = r.option();
        j.requester = r.requester();
        try {
            j.requestJson = json.writeValueAsString(r);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        try {
            if (r.opaPath() != null && !r.opaPath().isBlank()) {
                opa.putData(r.opaPath(), r.opaValue());
                j.connector = "opa";
                j.message = "Published " + r.opaPath() + " to OPA";
            } else {
                Connector c = connectorFor(r.capability());
                j.connector = c.name();
                j.message = c.grant(r);
                j.expiresAt = expiry(r, Instant.now());
            }
            j.status = Job.Status.SUCCEEDED;
        } catch (ApiException e) {
            // A membership waiting for KTs is not an error: it goes through once they are complete.
            boolean pendingKt = "KT_INCOMPLETE".equals(e.code());
            if (!pendingKt) {
                log.warn("Provisioning failed for {}: {}", r.requestId(), e.getMessage());
            }
            j.status = pendingKt ? Job.Status.PENDING_KT : Job.Status.FAILED;
            j.message = pendingKt ? WAITING_FOR_KTS + e.getMessage() : e.getMessage();
        } catch (RuntimeException e) {
            log.warn("Provisioning failed for {}: {}", r.requestId(), e.getMessage());
            j.status = Job.Status.FAILED;
            j.message = e.getMessage();
        }
        Job saved = jobs.save(j);
        String capability = r.capability().toLowerCase(Locale.ROOT);
        boolean directoryAction = capability.contains("ad group") || capability.contains("member");
        boolean journey = capability.contains("joiner journey") || capability.contains("leaver journey");
        boolean succeeded = saved.status == Job.Status.SUCCEEDED;
        boolean waiting = saved.status == Job.Status.PENDING_KT;
        events.audit("provisioner", journey ? "journey." + (succeeded ? "started" : "failed")
                        : waiting ? "directory.action.waiting_for_kts"
                        : directoryAction ? "directory.action." + (succeeded ? "completed" : "failed")
                        : "access." + (succeeded ? "granted" : "failed"),
                r.requestId(), saved.message);
        events.notify(r.requester(), journey ? (succeeded ? r.capability() + " started" : r.capability() + " failed")
                        : waiting ? "Pending KT completion"
                        : directoryAction ? "Directory change " + (succeeded ? "completed" : "failed")
                        : "Access " + (succeeded ? "granted" : "failed"),
                r.requestId() + ": " + saved.message);
        publishCompleted(saved);
        return saved;
    }

    @Transactional
    public Job retry(long jobId) {
        Job old = jobs.findById(jobId).orElseThrow(() -> ApiException.notFound("Job"));
        if (old.status != Job.Status.FAILED && old.status != Job.Status.PENDING_KT) {
            throw ApiException.conflict("NOT_FAILED", "Only a failed or pending job can be retried");
        }
        try {
            return grant(json.readValue(old.requestJson, GrantRequest.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Revokes the active grant of a request: on expiry, or ad hoc (HR or the manager, through the
     * BFF). Revoking a leaver journey removes all of that person's access first.
     */
    @Transactional
    public Job revoke(String requestId) {
        Job j = jobs.findByRequestIdOrderByIdDesc(requestId).stream()
                .filter(x -> x.status == Job.Status.SUCCEEDED).findFirst()
                .orElseThrow(() -> ApiException.notFound("Active grant for " + requestId));
        GrantRequest r = read(j);
        if (r.capability().equalsIgnoreCase(LEAVER_JOURNEY)) {
            return markRevoked(j, removeAllAccessOf(r.requester(), requestId), null);
        }
        return markRevoked(j, connectorFor(r.capability()).revoke(r), null);
    }

    /** What happens to one of a person's grants when they leave. */
    enum LeaverRemoval {
        /** Take the access away through the connector. */
        REVOKE,
        /**
         * Nothing to call: a group membership (already removed with all the person's memberships)
         * or their joiner journey. Only record it.
         */
        RECORD,
        /** Not the leaver's own access (a policy change, a group they created, someone else's membership). */
        KEEP
    }

    static LeaverRemoval leaverRemoval(GrantRequest grant, String leaver) {
        String capability = grant.capability();
        if (grant.opaPath() != null && !grant.opaPath().isBlank()) return LeaverRemoval.KEEP;
        if (capability.equalsIgnoreCase(LEAVER_JOURNEY)) return LeaverRemoval.KEEP;
        if (capability.equalsIgnoreCase(JourneyPlanner.JOINER)) {
            return leaver.equalsIgnoreCase(grant.requester()) ? LeaverRemoval.RECORD : LeaverRemoval.KEEP;
        }
        if (capability.equalsIgnoreCase("Create an AD group")) return LeaverRemoval.KEEP;
        if (capability.equalsIgnoreCase("Add member to AD group")) {
            boolean adds = !grant.option().equalsIgnoreCase("Remove a member");
            return adds && leaver.equalsIgnoreCase(trim(grant.directoryTargetUser()))
                    ? LeaverRemoval.RECORD : LeaverRemoval.KEEP;
        }
        return leaver.equalsIgnoreCase(grant.requester()) ? LeaverRemoval.REVOKE : LeaverRemoval.KEEP;
    }

    /**
     * Removes everything a leaver holds: every directory membership and every other active grant
     * of theirs. Each grant is revoked on its own, so one failing connector does not stop the rest;
     * a failure is audited for follow-up. Returns the summary stored on the leaver's job.
     */
    private String removeAllAccessOf(String leaver, String leaverRequestId) {
        LocalDirectoryService.LeaverCleanup directoryCleanup = directory.removeAllMembershipsOf(leaver, leaverRequestId);
        int cancelledKts = directory.cancelOpenKtsOf(leaver, leaverRequestId);
        int revoked = 0;
        List<String> failed = new ArrayList<>();
        for (Job other : jobs.findByStatusOrderByIdAsc(Job.Status.SUCCEEDED)) {
            if (other.requestId.equals(leaverRequestId)) continue;
            GrantRequest grant = read(other);
            String reason = "Leaver " + leaver + " (" + leaverRequestId + ")";
            try {
                switch (leaverRemoval(grant, leaver)) {
                    case KEEP -> { continue; }
                    case RECORD -> markRevoked(other, (grant.directoryGroupName() == null
                            ? "Closed " + grant.capability().toLowerCase(Locale.ROOT)
                            : "Removed " + trim(grant.directoryTargetUser()) + " from " + grant.directoryGroupName())
                            + ". " + reason, leaverRequestId);
                    case REVOKE -> markRevoked(other, connectorFor(grant.capability()).revoke(grant) + ". " + reason,
                            leaverRequestId);
                }
                revoked++;
            } catch (RuntimeException e) {
                log.warn("Could not revoke {} for leaver {}: {}", other.requestId, leaver, e.getMessage());
                failed.add(other.requestId);
                events.audit("provisioner", "access.revoke_failed", other.requestId,
                        reason + ": could not revoke, follow up by hand. " + e.getMessage());
            }
        }
        StringBuilder summary = new StringBuilder("Removed all access for ").append(leaver).append(": ")
                .append(revoked).append(revoked == 1 ? " grant" : " grants").append(" revoked, ")
                .append(directoryCleanup.removedFrom().size())
                .append(directoryCleanup.removedFrom().size() == 1 ? " group membership" : " group memberships")
                .append(" removed");
        if (cancelledKts > 0) summary.append(", ").append(cancelledKts).append(" open KTs cancelled");
        if (!failed.isEmpty()) summary.append("; could not revoke ").append(String.join(", ", failed));
        if (!directoryCleanup.stillOwned().isEmpty()) {
            summary.append("; still owns ").append(String.join(", ", directoryCleanup.stillOwned()))
                    .append(", choose a new owner");
        }
        log.info("[leaver] {}", summary);
        return summary.toString();
    }

    private Job markRevoked(Job j, String message, String causeRequestId) {
        j.message = message;
        j.status = Job.Status.REVOKED;
        events.audit("provisioner", "access.revoked", j.requestId, j.message);
        events.notify(j.requester, "Access removed", j.requestId + ": " + j.message);
        Job saved = jobs.save(j);
        publishCompleted(saved, causeRequestId);
        return saved;
    }

    // ---- journey KTs ----------------------------------------------------------------

    /**
     * Marks a journey's KT complete or open again. Completing one may be the last thing a
     * group membership was waiting for: those are granted now.
     */
    @Transactional
    public LocalDirectoryService.JourneyKtView completeJourneyKt(String journeyRequestId, String ktName,
                                                                 boolean completed, String evidence, String actor) {
        LocalDirectoryService.JourneyKtView kt = directory.completeJourneyKt(journeyRequestId, ktName, completed,
                evidence, actor);
        if (completed) {
            grantWaitingMemberships(kt.attendee());
        }
        return kt;
    }

    /**
     * Retries the memberships of {@code username} that failed only for missing KTs, once every KT
     * their group requires is complete. Returns how many were granted.
     */
    @Transactional
    public int grantWaitingMemberships(String username) {
        int granted = 0;
        List<Job> waiting = new ArrayList<>(jobs.findByStatusOrderByIdAsc(Job.Status.PENDING_KT));
        // Jobs from before PENDING_KT existed were stored as FAILED with the waiting message.
        jobs.findByStatusOrderByIdAsc(Job.Status.FAILED).stream()
                .filter(j -> j.message != null && j.message.startsWith(WAITING_FOR_KTS)).forEach(waiting::add);
        for (Job pending : waiting) {
            if (jobs.findByRequestIdOrderByIdDesc(pending.requestId).get(0).id != pending.id.longValue()) continue;
            GrantRequest r = read(pending);
            if (!username.equalsIgnoreCase(trim(r.directoryTargetUser()))) continue;
            if (!directory.incompleteKts(r.directoryGroupName(), username).isEmpty()) continue;
            if (retry(pending.id).status == Job.Status.SUCCEEDED) granted++;
        }
        return granted;
    }

    /**
     * Jobs stored before PENDING_KT existed were FAILED with the waiting message. Mark the latest
     * one of each request PENDING_KT and tell request-service, so the request shows "Pending KT
     * completion" instead of "Failed". Runs on start-up; does nothing once converted.
     */
    @Transactional
    public int convertLegacyPendingKt() {
        int converted = 0;
        for (Job j : jobs.findByStatusOrderByIdAsc(Job.Status.FAILED)) {
            if (j.message == null || !j.message.startsWith(WAITING_FOR_KTS)) continue;
            if (jobs.findByRequestIdOrderByIdDesc(j.requestId).get(0).id != j.id.longValue()) continue;
            j.status = Job.Status.PENDING_KT;
            jobs.save(j);
            publishCompleted(j);
            converted++;
        }
        if (converted > 0) {
            log.info("Marked {} membership(s) waiting for KTs as PENDING_KT", converted);
        }
        return converted;
    }

    private GrantRequest read(Job j) {
        try {
            return json.readValue(j.requestJson, GrantRequest.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /** Tells the request service how a job ended. Sent after the job is committed. */
    private void publishCompleted(Job j) {
        publishCompleted(j, null);
    }

    private void publishCompleted(Job j, String causeRequestId) {
        events.publish(Topics.PROVISIONING_COMPLETED, j.requestId, new ProvisioningCompleted(EventPublisher.newId(),
                Instant.now(), j.requestId, j.id, ProvisioningCompleted.Status.valueOf(j.status.name()), j.message,
                j.expiresAt, causeRequestId));
    }

    /**
     * Every hour: take away access whose end date has passed. A leaver's job removes their other
     * grants too, so a job in the list may already be revoked by the time it is reached.
     */
    @Scheduled(cron = "0 0 * * * *")
    @Transactional
    public void revokeExpired() {
        for (Job j : jobs.findByStatusAndExpiresAtBefore(Job.Status.SUCCEEDED, Instant.now().truncatedTo(ChronoUnit.SECONDS))) {
            if (j.status != Job.Status.SUCCEEDED) continue;
            log.info("Expiring {}", j.requestId);
            try {
                revoke(j.requestId);
            } catch (RuntimeException e) {
                log.warn("Could not expire {}: {}", j.requestId, e.getMessage());
                events.audit("provisioner", "access.revoke_failed", j.requestId,
                        "Expiry could not revoke this access, follow up by hand. " + e.getMessage());
            }
        }
    }

    public List<Job> forRequest(String requestId) {
        return jobs.findByRequestIdOrderByIdDesc(requestId);
    }
}
