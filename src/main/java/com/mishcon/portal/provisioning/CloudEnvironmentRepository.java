package com.mishcon.portal.provisioning;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CloudEnvironmentRepository extends JpaRepository<CloudEnvironment, String> {
    List<CloudEnvironment> findAllByOrderByNameAsc();
}
