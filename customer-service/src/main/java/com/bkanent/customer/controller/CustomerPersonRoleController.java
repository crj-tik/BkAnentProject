package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.model.CustomerPersonRoleView;
import com.bkanent.customer.service.CustomerPersonRoleProjectionService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/customers/persons")
public class CustomerPersonRoleController {
    private final CustomerPersonRoleProjectionService projections;
    public CustomerPersonRoleController(CustomerPersonRoleProjectionService projections){this.projections=projections;}
    @GetMapping
    public ResponseEntity<ApiResponse<List<CustomerPersonRoleView>>> list(
            @RequestParam(name="roleCode",required=false) String role,
            @RequestParam(name="keyword",required=false) String keyword,
            @RequestParam(name="intention",required=false) String intention) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(projections.list(role,keyword,intention)));
    }
    @GetMapping("/{personId}")
    public ResponseEntity<ApiResponse<CustomerPersonRoleView>> detail(@PathVariable(name="personId") String personId,
            @RequestParam(name="roleCode",required=false) String role) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(projections.detail(personId,role)));
    }
}
