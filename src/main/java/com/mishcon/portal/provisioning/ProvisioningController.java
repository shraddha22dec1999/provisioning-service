package com.mishcon.portal.provisioning;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
public class ProvisioningController {
    private final ProvisioningService service;
    private final LocalDirectoryService directory;

    public ProvisioningController(ProvisioningService service, LocalDirectoryService directory) {
        this.service = service;
        this.directory = directory;
    }

    public record JobView(long id, String requestId, String connector, String capability, String option, String status,
                          String message, Instant createdAt, Instant expiresAt) {
        static JobView of(Job j) {
            return new JobView(j.id, j.requestId, j.connector, j.capability, j.optionName, j.status.name(),
                    j.message, j.createdAt, j.expiresAt);
        }
    }

    @GetMapping("/api/v1/provisioning/jobs")
    public List<JobView> byRequest(@RequestParam String requestId) {
        return service.forRequest(requestId).stream().map(JobView::of).toList();
    }

    @PostMapping("/api/v1/provisioning/jobs/{id}/retry")
    public JobView retry(@PathVariable long id) {
        return JobView.of(service.retry(id));
    }

    public record KtUpdate(@NotNull Boolean completed, @Size(max = 1000) String evidence) {}

    /** The KTs a joiner or leaver journey scheduled. The BFF shows them on the journey. */
    @GetMapping("/api/v1/provisioning/journeys/{requestId}/kts")
    public List<LocalDirectoryService.JourneyKtView> journeyKts(@PathVariable String requestId) {
        return directory.journeyKts(requestId);
    }

    /** Mark a journey's KT complete or open. The BFF checks OPA's complete_kt rule first. */
    @PutMapping("/api/v1/provisioning/journeys/{requestId}/kts/{ktName}")
    public LocalDirectoryService.JourneyKtView completeKt(@PathVariable String requestId, @PathVariable String ktName,
                                                          @Valid @RequestBody KtUpdate in,
                                                          @RequestHeader("X-User") String actor) {
        return service.completeJourneyKt(requestId, ktName, in.completed(), in.evidence(), actor);
    }

    @PostMapping("/api/v1/provisioning/revocations")
    public JobView revoke(@RequestBody Map<String, String> body) {
        return JobView.of(service.revoke(body.getOrDefault("requestId", "")));
    }
}
