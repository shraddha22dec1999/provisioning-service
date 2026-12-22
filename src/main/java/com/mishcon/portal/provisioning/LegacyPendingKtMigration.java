package com.mishcon.portal.provisioning;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Runs after {@link StatusConstraintMigration}, which lets the jobs table hold PENDING_KT. */
@Component
class LegacyPendingKtMigration implements ApplicationRunner {
    private final ProvisioningService service;

    LegacyPendingKtMigration(ProvisioningService service) {
        this.service = service;
    }

    @Override
    public void run(ApplicationArguments args) {
        service.convertLegacyPendingKt();
    }
}
