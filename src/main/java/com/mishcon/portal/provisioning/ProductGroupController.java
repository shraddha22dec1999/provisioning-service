package com.mishcon.portal.provisioning;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Lets any employee see which group admin will approve their Product access request. */
@RestController
public class ProductGroupController {
    private final LocalDirectoryService directory;

    public ProductGroupController(LocalDirectoryService directory) {
        this.directory = directory;
    }

    @GetMapping("/api/v1/provisioning/product-groups")
    public List<LocalDirectoryService.ProductGroupView> productGroups() {
        return directory.productRoleGroups();
    }
}
