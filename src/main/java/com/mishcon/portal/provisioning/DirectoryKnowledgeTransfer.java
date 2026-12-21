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
@Table(name = "directory_knowledge_transfers", uniqueConstraints =
        @UniqueConstraint(columnNames = {"user_canonical_name", "kt_canonical_name"}))
public class DirectoryKnowledgeTransfer {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;
    @Column(nullable = false, length = 256)
    String username;
    @Column(name = "user_canonical_name", nullable = false, length = 256)
    String userCanonicalName;
    @Column(name = "kt_name", nullable = false, length = 128)
    String ktName;
    @Column(name = "kt_canonical_name", nullable = false, length = 128)
    String ktCanonicalName;
    boolean completed;
    @Column(length = 1000)
    String evidence;
    @Column(nullable = false, length = 256)
    String updatedBy;
    Instant updatedAt = Instant.now();

    protected DirectoryKnowledgeTransfer() {}
}
