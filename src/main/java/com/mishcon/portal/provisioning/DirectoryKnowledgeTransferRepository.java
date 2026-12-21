package com.mishcon.portal.provisioning;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

interface DirectoryKnowledgeTransferRepository extends JpaRepository<DirectoryKnowledgeTransfer, Long> {
    Optional<DirectoryKnowledgeTransfer> findByUserCanonicalNameAndKtCanonicalName(
            String userCanonicalName, String ktCanonicalName);
}
