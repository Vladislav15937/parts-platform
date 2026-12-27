package ru.partsflow.platform.features;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import ru.partsflow.platform.admin.ServiceAdminPrincipal;
import ru.partsflow.platform.tenant.TenantContext;

import java.util.List;

@RestController
public class FeatureFlagController {
    private final FeatureFlags flags;

    public FeatureFlagController(FeatureFlags flags) {
        this.flags = flags;
    }

    @GetMapping("/api/features")
    public Availability availability() {
        return new Availability(flags.enabled(FeatureFlags.RETURNS, TenantContext.require()),
                flags.enabled(FeatureFlags.MOVES, TenantContext.require()));
    }

    @GetMapping("/api/admin/features")
    public List<FeatureFlags.Flag> list() {
        return flags.list();
    }

    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @PutMapping("/api/admin/features/{key}")
    public void change(@PathVariable String key, @RequestBody FeatureFlags.Change request) {
        flags.change(key, request, (ServiceAdminPrincipal) SecurityContextHolder.getContext()
                .getAuthentication().getPrincipal());
    }

    @GetMapping("/api/admin/features/{key}/history")
    public FeatureFlags.History history(@PathVariable String key) {
        return flags.history(key);
    }

    public record Availability(boolean returns, boolean stagedMoves) { }
}
