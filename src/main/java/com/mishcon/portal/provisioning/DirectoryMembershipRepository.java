package com.mishcon.portal.provisioning;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

interface DirectoryMembershipRepository extends JpaRepository<DirectoryMembership, Long> {
    List<DirectoryMembership> findAllByGroupCanonicalNameOrderByUserCanonicalNameAsc(String groupCanonicalName);
    List<DirectoryMembership> findAllByUserCanonicalNameOrderByGroupCanonicalNameAsc(String userCanonicalName);
    Optional<DirectoryMembership> findByGroupCanonicalNameAndUserCanonicalName(
            String groupCanonicalName, String userCanonicalName);
}
