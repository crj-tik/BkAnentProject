package com.bkanent.auth.authorization;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/auth/authorization/commission-rate-supervisors")
@ConditionalOnProperty(prefix="auth.authorization",name="enabled",havingValue="true")
public class CommissionRateSupervisorController {
    private final CommissionRateSupervisorManagement service;
    public CommissionRateSupervisorController(CommissionRateSupervisorManagement service){this.service=service;}
    @GetMapping("/v1")
    public ResponseEntity<?> list(@RequestHeader(value="Authorization",required=false) String auth,
                                  @RequestParam(defaultValue="30") int limit,@RequestParam(required=false) String before){
        return result(service.list(bearer(auth),limit,before));
    }
    @GetMapping("/candidates/v1")
    public ResponseEntity<?> candidates(@RequestHeader(value="Authorization",required=false) String auth,
                  @RequestParam(required=false) String search,@RequestParam(defaultValue="30") int limit,@RequestParam(required=false) String before){
        return result(service.candidates(bearer(auth),search,limit,before));
    }
    @GetMapping("/{relationId}/v1")
    public ResponseEntity<?> detail(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String relationId){
        return result(service.get(bearer(auth),relationId));
    }
    @PostMapping("/v1")
    public ResponseEntity<?> configure(@RequestHeader(value="Authorization",required=false) String auth,
                                        @RequestBody CommissionRateSupervisorManagement.ProposalInput body){
        return result(service.configure(bearer(auth),body));
    }
    @PostMapping("/{relationId}/review/v1")
    public ResponseEntity<?> review(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String relationId,
                                    @RequestBody CommissionRateSupervisorManagement.ReviewInput body){
        return result(service.review(bearer(auth),relationId,body));
    }
    private static String bearer(String value){
        if(value==null||!value.startsWith("Bearer ")||value.length()<=7||value.substring(7).contains(" "))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Bearer access token required");
        return value.substring(7);
    }
    private static ResponseEntity<?> result(Object body){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);}
}
