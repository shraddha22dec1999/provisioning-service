package com.mishcon.portal.provisioning;

import java.time.Instant;
import java.util.List;

/** One target system. Add a class that implements this to support a new system. */
public interface Connector {
    /** Short name stored on the job, for example "github". */
    String name();

    /** True when this connector handles the capability, for example "Grant repository access". */
    boolean supports(String capability);

    /** For connectors that need more than the capability to decide. */
    default boolean supports(GrantRequest r) {
        return supports(r.capability());
    }

    /** What a grant does to an earlier request: gives it a new end date, or ends it when expiresAt is null. */
    record FollowUp(String requestId, Instant expiresAt) {
        static FollowUp end(String requestId) {
            return new FollowUp(requestId, null);
        }
    }

    /** Runs before grant. Throw an exception to refuse; nothing has changed yet. */
    default List<FollowUp> prepare(GrantRequest r) {
        return List.of();
    }

    /** An earlier grant now ends later. */
    default void extended(GrantRequest r, Instant expiresAt) {}

    /** False for things that belong to a team rather than to the person who asked. */
    default boolean endsWhenPersonLeaves(String capability) {
        return true;
    }

    /** Gives the access. Throw an exception to mark the job as failed. */
    String grant(GrantRequest r);

    /** Takes the access away again. */
    String revoke(GrantRequest r);
}
