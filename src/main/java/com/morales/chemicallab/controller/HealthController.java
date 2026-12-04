package com.morales.chemicallab.controller;

import com.morales.chemicallab.dto.SystemHealthResponse;
import com.morales.chemicallab.service.SystemHealthService;
import org.springframework.http.ResponseEntity;
import org.springframework.http.CacheControl;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.service.InstitutionalAdministration;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    private final SystemHealthService systemHealthService;

    private final InstitutionalAdministration administration;
    public HealthController(SystemHealthService systemHealthService, InstitutionalAdministration administration) {
        this.administration = administration;
        this.systemHealthService = systemHealthService;
    }

    /** Public liveness probe. Detailed health requires platform authority. */
    @GetMapping("/api/health")
    public ResponseEntity<Map<String,String>> health() {
        return ResponseEntity.ok(Map.of("status","UP"));
    }

    @GetMapping("/api/platform/status/v1")
    public ResponseEntity<SystemHealthResponse> platformStatus(@AuthenticationPrincipal SessionPrincipal actor) {
        administration.requirePlatform(actor);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(systemHealthService.check());
    }
}
