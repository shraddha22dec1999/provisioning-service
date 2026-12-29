package com.mishcon.portal.provisioning;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** An environment in the local cloud simulator. */
@Entity
@Table(name = "cloud_environments")
public class CloudEnvironment {
    @Id
    String name;
    /** The account it lives in: Development, Test or Production. */
    String account;
    String application;
    String region;
    String size;
    String requestedBy;
    /** The request that created it. When that grant ends, the environment goes. */
    String requestId;
    Instant createdAt = Instant.now();
    /** Null means it stays until it is decommissioned. */
    Instant expiresAt;

    protected CloudEnvironment() {}

    CloudEnvironment(String name) {
        this.name = name;
    }
}
