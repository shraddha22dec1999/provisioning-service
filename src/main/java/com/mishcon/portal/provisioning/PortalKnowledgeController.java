package com.mishcon.portal.provisioning;

import org.springframework.web.bind.annotation.*;

/** The portal's own KT document: has the signed-in person confirmed that they read it? */
@RestController
@RequestMapping("/api/v1/provisioning/portal-kt")
public class PortalKnowledgeController {
    private final LocalDirectoryService directory;

    public PortalKnowledgeController(LocalDirectoryService directory) {
        this.directory = directory;
    }

    @GetMapping
    public LocalDirectoryService.KnowledgeTransferView status(@RequestHeader("X-User") String user) {
        return directory.portalKt(user);
    }

    /** Internal: request-service asks before it accepts an access request. */
    @GetMapping("/internal/{username}")
    public LocalDirectoryService.KnowledgeTransferView statusOf(@PathVariable String username) {
        return directory.portalKt(username);
    }

    /** People confirm for themselves only: there is no username to pass. */
    @PostMapping("/confirmation")
    public LocalDirectoryService.KnowledgeTransferView confirm(@RequestHeader("X-User") String user) {
        return directory.confirmPortalKt(user);
    }
}
