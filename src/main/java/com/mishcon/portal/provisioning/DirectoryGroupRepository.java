package com.mishcon.portal.provisioning;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

interface DirectoryGroupRepository extends JpaRepository<DirectoryGroup, Long> {
    Optional<DirectoryGroup> findByCanonicalName(String canonicalName);
    List<DirectoryGroup> findAllByOrderByCanonicalNameAsc();
    List<DirectoryGroup> findAllByOwnerCanonicalNameOrderByCanonicalNameAsc(String ownerCanonicalName);
}
