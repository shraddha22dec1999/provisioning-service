package com.mishcon.portal.provisioning;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** A resource group, with its tags and budget, in the local cloud simulator. */
@Entity
@Table(name = "cloud_resource_groups")
public class CloudResourceGroup {
    @Id
    String name;
    String account;
    String region;
    String application;
    String costCentre;
    /** In euros. */
    int monthlyBudget;
    String requestedBy;
    /** The request that created it. */
    String requestId;
    Instant createdAt = Instant.now();

    protected CloudResourceGroup() {}

    CloudResourceGroup(String name) {
        this.name = name;
    }
}
