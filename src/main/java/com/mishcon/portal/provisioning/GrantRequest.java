package com.mishcon.portal.provisioning;

import com.mishcon.portal.common.events.PersonChange;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** What to grant. Built from a ProvisioningRequested event, and stored on each job so it can be retried. */
public record GrantRequest(
        @NotBlank String requestId,
        @NotBlank String catalogueId,
        @NotBlank String capability,
        @NotBlank String option,
        @NotBlank String requester,
        boolean permanent,
        @Min(0) @Max(24) int months,
        @Min(0) @Max(30) int days,
        String cmdbCiId,
        String freshserviceServiceItemId,
        /** Optional. For an approved OPA change: the data path, for example catalogs/iam_catalogue/visible_to. */
        String opaPath,
        /** Optional. The new value for opaPath: any JSON (object, array, string...). */
        Object opaValue,
        String directoryGroupName,
        String directoryGroupDescription,
        String directoryTargetUser,
        List<String> directoryRequiredKts,
        Instant expiresAt,
        /** Optional. Set for joiner and leaver requests. */
        PersonChange person,
        String targetUser,
        Map<String, String> details) {
    public GrantRequest {
        details = details == null ? Map.of() : Map.copyOf(details);
    }

    public GrantRequest(String requestId, String catalogueId, String capability, String option, String requester,
                        boolean permanent, int months, int days, String cmdbCiId, String freshserviceServiceItemId,
                        String opaPath, Object opaValue, String directoryGroupName, String directoryGroupDescription,
                        String directoryTargetUser, List<String> directoryRequiredKts, Instant expiresAt,
                        PersonChange person) {
        this(requestId, catalogueId, capability, option, requester, permanent, months, days, cmdbCiId,
                freshserviceServiceItemId, opaPath, opaValue, directoryGroupName, directoryGroupDescription,
                directoryTargetUser, directoryRequiredKts, expiresAt, person, null, Map.of());
    }

    /** The same grant for one group, when a request covers several repositories. */
    GrantRequest forGroup(String group) {
        return new GrantRequest(requestId, catalogueId, capability, option, requester, permanent, months, days, cmdbCiId,
                freshserviceServiceItemId, opaPath, opaValue, group, directoryGroupDescription,
                targetUser == null ? directoryTargetUser : targetUser, directoryRequiredKts, expiresAt, person,
                targetUser, details);
    }

    /** The same grant for someone else: a joiner's baseline access is theirs, not the manager's who asked. */
    GrantRequest forUser(String user, String option) {
        return new GrantRequest(requestId, catalogueId, capability, option, user, permanent, months, days, cmdbCiId,
                freshserviceServiceItemId, opaPath, opaValue, directoryGroupName, directoryGroupDescription,
                directoryTargetUser, directoryRequiredKts, expiresAt, person, targetUser, details);
    }
}
