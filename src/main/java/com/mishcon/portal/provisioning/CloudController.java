package com.mishcon.portal.provisioning;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/provisioning/cloud")
public class CloudController {
    private final CloudService cloud;

    public CloudController(CloudService cloud) {
        this.cloud = cloud;
    }

    public record CheckRequest(@NotBlank String capability, @NotBlank String option, @NotBlank String person,
                               @NotNull Map<String, String> details) {}

    /** The environments and resource groups that exist, for the catalogue page and the request form. */
    @GetMapping
    public CloudService.CloudView view() {
        return cloud.view();
    }

    /** Internal: request-service asks before it accepts a request. */
    @PostMapping("/internal/check")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void check(@Valid @RequestBody CheckRequest in) {
        cloud.check(in.capability(), in.option(), in.person(), in.details());
    }
}
