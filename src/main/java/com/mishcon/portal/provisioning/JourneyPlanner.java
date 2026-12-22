package com.mishcon.portal.provisioning;

import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Schedules the knowledge transfers of a joiner or leaver journey from the person's plan in OPA
 * (portal/lifecycle/joiner_plan and leaver_plan). The access a joiner gets is raised by
 * request-service; this only handles KTs.
 *
 * <ul>
 *   <li>Joiner: the joiner attends each KT. Due on start date + day. Trainer "manager" is the
 *       joiner's L1.</li>
 *   <li>Leaver: handover KTs. The leaver gives them to their backup owner, due on the last
 *       working day + day (a negative day is before it).</li>
 * </ul>
 */
@Component
class JourneyPlanner {
    private static final Logger log = LoggerFactory.getLogger(JourneyPlanner.class);
    static final String JOINER = "Joiner journey";
    static final String LEAVER = "Leaver journey";

    private final OpaClient opa;
    private final LocalDirectoryService directory;
    private final EventPublisher events;

    JourneyPlanner(OpaClient opa, LocalDirectoryService directory, EventPublisher events) {
        this.opa = opa;
        this.directory = directory;
        this.events = events;
    }

    record PlannedKt(String name, String trainer, int day) {}

    String startJoiner(GrantRequest r) {
        String joiner = r.requester();
        LocalDate start = r.journeyDate() != null ? r.journeyDate() : LocalDate.now(ZoneOffset.UTC);
        String manager = firstL1(joiner);
        int scheduled = 0;
        for (PlannedKt kt : plannedKts("portal/lifecycle/joiner_plan", joiner)) {
            String trainer = "manager".equals(kt.trainer()) ? manager : kt.trainer();
            if (trainer == null) {
                log.warn("No trainer for {} ({}): {} has no L1", kt.name(), r.requestId(), joiner);
                continue;
            }
            LocalDate due = start.plusDays(kt.day());
            directory.scheduleKt(joiner, kt.name(), trainer, due, r.requestId(),
                    DirectoryKnowledgeTransfer.Kind.ONBOARDING);
            events.notify(trainer, "KT to give: " + kt.name(), "Give \"" + kt.name() + "\" to new joiner " + joiner
                    + " by " + due + ". Mark it complete on " + r.requestId() + ".");
            scheduled++;
        }
        events.audit("provisioner", "journey.kts_scheduled", r.requestId(),
                scheduled + " onboarding KTs scheduled for " + joiner + " from " + start);
        return "Onboarding started for " + joiner + " (starts " + start + "): " + scheduled
                + " knowledge transfers scheduled";
    }

    String startLeaver(GrantRequest r) {
        String leaver = r.requester();
        LocalDate lastDay = r.journeyDate() != null ? r.journeyDate() : LocalDate.now(ZoneOffset.UTC);
        String backup = r.backupOwner();
        int scheduled = 0;
        if (backup != null && !backup.isBlank()) {
            for (PlannedKt kt : plannedKts("portal/lifecycle/leaver_plan", leaver)) {
                String name = handoverName(leaver, kt.name());
                LocalDate due = lastDay.plusDays(kt.day());
                directory.scheduleKt(backup, name, leaver, due, r.requestId(), DirectoryKnowledgeTransfer.Kind.HANDOVER);
                scheduled++;
            }
            if (scheduled > 0) {
                events.notify(backup, "Handover from " + leaver, leaver + " is leaving on " + lastDay + " and hands "
                        + scheduled + " topics over to you. See " + r.requestId() + ".");
                events.notify(leaver, "Your handover is scheduled", scheduled + " handover KTs to give to " + backup
                        + " before " + lastDay + ". See " + r.requestId() + ".");
            }
        }
        events.audit("provisioner", "journey.kts_scheduled", r.requestId(),
                scheduled + " handover KTs scheduled from " + leaver + " to " + backup);
        return "All access for " + leaver + " is removed at the end of " + lastDay + "; " + scheduled
                + " handover KTs scheduled with " + backup;
    }

    static String handoverName(String leaver, String topic) {
        String name = "Handover from " + leaver + ": " + topic;
        return name.length() <= 128 ? name : name.substring(0, 128);
    }

    private List<PlannedKt> plannedKts(String planPath, String user) {
        Object kts = opa.query(planPath, Map.of("user", user)).get("kts");
        List<PlannedKt> out = new ArrayList<>();
        for (Object entry : kts instanceof List<?> list ? list : List.of()) {
            if (entry instanceof Map<?, ?> kt && kt.get("name") instanceof String name && !name.isBlank()) {
                int day = kt.get("day") instanceof Number n ? n.intValue() : 0;
                out.add(new PlannedKt(name, kt.get("trainer") instanceof String t ? t : null, day));
            }
        }
        return out;
    }

    private String firstL1(String user) {
        Object l1 = opa.query("portal/profile/profile", Map.of("user", user)).get("l1");
        return l1 instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof String s ? s : null;
    }
}
