package com.mishcon.portal.provisioning;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CloudResourceGroupRepository extends JpaRepository<CloudResourceGroup, String> {
    List<CloudResourceGroup> findAllByOrderByNameAsc();
}
