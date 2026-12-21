package com.mishcon.portal.provisioning;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

@Entity
@Table(name = "directory_memberships", uniqueConstraints =
        @UniqueConstraint(columnNames = {"group_canonical_name", "user_canonical_name"}))
public class DirectoryMembership {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;
    @Column(name = "group_canonical_name", nullable = false, length = 128)
    String groupCanonicalName;
    @Column(nullable = false, length = 128)
    String groupName;
    @Column(nullable = false, length = 256)
    String username;
    @Column(name = "user_canonical_name", nullable = false, length = 256)
    String userCanonicalName;
    Instant addedAt = Instant.now();
    Instant expiresAt;

    protected DirectoryMembership() {}
}
