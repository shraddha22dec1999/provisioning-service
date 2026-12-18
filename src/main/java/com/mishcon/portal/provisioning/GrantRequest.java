package com.mishcon.portal.provisioning;

import com.mishcon.portal.common.events.PersonChange;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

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
        /** Optional. For an approved OPA change: the data path, for example catalogs/iam_catalogue/visible_to. */
        String opaPath,
        /** Optional. The new value for opaPath: any JSON (object, array, string...). */
        Object opaValue,
        /** Optional. Set for joiner and leaver requests. */
        PersonChange person) {

    /** The same grant for someone else: a joiner's baseline access is theirs, not the manager's who asked. */
    GrantRequest forUser(String user, String option) {
        return new GrantRequest(requestId, catalogueId, capability, option, user, permanent, months, days, opaPath,
                opaValue, person);
    }
}
