package com.mishcon.portal.provisioning;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.time.LocalDate;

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

    /** Set when a joiner or leaver journey scheduled this KT. */
    public enum Kind { ONBOARDING, HANDOVER }

    @Enumerated(EnumType.STRING)
    Kind kind;
    /** Who gives the KT. */
    @Column(length = 256)
    String trainer;
    LocalDate dueDate;
    /** The joiner or leaver journey that scheduled it. */
    @Column(length = 32)
    String journeyRequestId;
    /** Set when it will not happen any more, for example the attendee left. */
    Instant cancelledAt;

    protected DirectoryKnowledgeTransfer() {}
}
