package com.mishcon.portal.provisioning;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OrderColumn;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "directory_groups", uniqueConstraints = @UniqueConstraint(columnNames = "canonical_name"))
public class DirectoryGroup {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;
    @Column(nullable = false, length = 128)
    String name;
    @Column(name = "canonical_name", nullable = false, length = 128)
    String canonicalName;
    @Column(length = 1000)
    String description;
    String ownerUsername;
    String ownerCanonicalName;
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "directory_group_required_kts", joinColumns = @JoinColumn(name = "group_id"))
    @Column(name = "kt_name", nullable = false, length = 128)
    @OrderColumn(name = "position")
    List<String> requiredKts = new ArrayList<>();

    protected DirectoryGroup() {}
}
