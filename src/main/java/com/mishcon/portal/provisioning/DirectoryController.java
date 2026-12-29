package com.mishcon.portal.provisioning;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/provisioning/directory")
public class DirectoryController {
    private final LocalDirectoryService directory;

    public DirectoryController(LocalDirectoryService directory) {
        this.directory = directory;
    }

    public record RegisterGroupRequest(@NotBlank @Size(max = 128) String name,
                                       @Size(max = 1000) String description,
                                       @Size(max = 50) List<@NotBlank @Size(max = 128) String> requiredKts,
                                       @Size(max = 5000) List<@NotBlank @Size(max = 256) String> members) {}
    public record KnowledgeTransferUpdate(@NotNull Boolean completed,
                                          @Size(max = 1000) String evidence) {}
    public record EnsureProductGroupRequest(@NotBlank @Size(max = 128) String name) {}

    @GetMapping("/groups")
    public List<LocalDirectoryService.GroupView> groups(@RequestParam(required = false) String q) {
        return directory.groups(q);
    }

    @GetMapping("/internal/groups/{groupName}/owner")
    public LocalDirectoryService.GroupOwnerView groupOwner(@PathVariable String groupName) {
        return directory.groupOwner(groupName);
    }

    @PostMapping("/internal/groups/ensure")
    public LocalDirectoryService.GroupOwnerView ensureProductGroup(
            @Valid @RequestBody EnsureProductGroupRequest input) {
        return directory.ensureProductGroup(input.name());
    }

    /** Register an existing group in the local simulator; this does not create an AD group. */
    @PostMapping("/groups/register")
    @ResponseStatus(HttpStatus.CREATED)
    public LocalDirectoryService.GroupView registerExisting(@Valid @RequestBody RegisterGroupRequest input,
                                                             @RequestHeader("X-User") String actor) {
        return directory.registerExisting(new LocalDirectoryService.ExistingGroup(
                input.name(), input.description(), input.requiredKts(), input.members()), actor);
    }

    @GetMapping("/groups/{groupName}/members")
    public List<LocalDirectoryService.MemberView> members(@PathVariable String groupName) {
        return directory.members(groupName);
    }

    @GetMapping("/users/{username}/groups")
    public List<LocalDirectoryService.GroupView> groupsForUser(@PathVariable String username) {
        return directory.groupsForUser(username);
    }

    @GetMapping("/groups/{groupName}/users/{username}/knowledge-transfers")
    public List<LocalDirectoryService.KnowledgeTransferView> knowledgeTransfers(
            @PathVariable String groupName, @PathVariable String username) {
        return directory.knowledgeTransfers(groupName, username);
    }

    @PutMapping("/users/{username}/knowledge-transfers/{ktName}")
    public LocalDirectoryService.KnowledgeTransferView updateKnowledgeTransfer(
            @PathVariable String username, @PathVariable String ktName,
            @Valid @RequestBody KnowledgeTransferUpdate input, @RequestHeader("X-User") String actor) {
        return directory.updateKnowledgeTransfer(username, ktName, input.completed(), input.evidence(), actor);
    }
}
