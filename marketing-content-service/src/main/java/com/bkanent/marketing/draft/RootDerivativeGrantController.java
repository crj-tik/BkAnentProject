package com.bkanent.marketing.draft;

import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/marketing/draft-images/derivative-applications")
class RootDerivativeGrantController {
    private final RootDerivativeGrantService grants;
    private final DerivativeStudioRefresh refresh = new DerivativeStudioRefresh();
    @org.springframework.beans.factory.annotation.Value("${marketing.derivative.studio-watch.enabled:false}")
    private boolean studioWatch;

    RootDerivativeGrantController(RootDerivativeGrantService grants) { this.grants = grants; }

    @PutMapping("/requests/{requestId}")
    ResponseEntity<ApiResponse<RootDerivativeGrantService.Application>> request(
            @PathVariable(name = "requestId") String requestId, @RequestBody JsonNode input) {
        return ok(grants.request(requestId, input));
    }

    @PutMapping("/requests/{requestId}/exact")
    ResponseEntity<ApiResponse<RootDerivativeGrantService.Application>> requestExact(
            @PathVariable(name = "requestId") String requestId, @RequestBody JsonNode input) {
        return ok(grants.requestExact(requestId, input));
    }

    @PutMapping("/{id}/decision")
    ResponseEntity<ApiResponse<RootDerivativeGrantService.Outcome>> decide(
            @PathVariable(name = "id") UUID id, @RequestBody JsonNode input) {
        return ok(grants.decide(id, input));
    }

    @PutMapping("/grants/{id}/revocation")
    ResponseEntity<ApiResponse<RootDerivativeGrantService.Revocation>> revoke(
            @PathVariable(name = "id") UUID id) {
        return ok(grants.revoke(id));
    }

    @GetMapping("/mine")
    ResponseEntity<ApiResponse<RootDerivativeGrantService.MinePage>> mine(
            @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "limit", defaultValue = "25") int limit) {
        return ok(grants.mine(after, limit));
    }

    @GetMapping("/{id}")
    ResponseEntity<?> get(@PathVariable(name = "id") UUID id,
            @RequestHeader(name = HttpHeaders.ACCEPT, required = false) String accept,
            @RequestHeader(name = "Last-Event-ID", required = false) String cursor) {
        if (!DerivativeStudioRefresh.accepts(accept)) return ok(grants.get(id));
        if (!studioWatch) return refresh.disabled();
        return refresh.watch("application:" + id,cursor,()->{
            var view=grants.get(id);
            return view.outcome()==null?"pending":view.outcome().decision().decisionId();
        });
    }

    @GetMapping("/sources/{source}/pending")
    ResponseEntity<?> pending(@PathVariable(name = "source") UUID source,
            @RequestHeader(name = HttpHeaders.ACCEPT, required = false) String accept,
            @RequestHeader(name = "Last-Event-ID", required = false) String cursor) {
        if (!DerivativeStudioRefresh.accepts(accept)) return ok(grants.pending(source));
        if (!studioWatch) return refresh.disabled();
        return refresh.watch("source:" + source,cursor,()->grants.pending(source).stream()
                .map(RootDerivativeGrantService.Application::applicationId).sorted()
                .collect(java.util.stream.Collectors.joining(",")));
    }

    private static <T> ResponseEntity<ApiResponse<T>> ok(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy(HttpHeaders.ACCEPT)
                .contentType(MediaType.APPLICATION_JSON).body(ApiResponse.ok(value));
    }
}
