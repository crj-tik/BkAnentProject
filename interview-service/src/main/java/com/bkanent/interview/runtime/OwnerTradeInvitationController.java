package com.bkanent.interview.runtime;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.interview.service.OwnerTradeInvitationService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.function.Supplier;

@RestController
@RequestMapping("/interviews")
public class OwnerTradeInvitationController {
    private final OwnerTradeInvitationService service;
    public OwnerTradeInvitationController(OwnerTradeInvitationService service){this.service=service;}

    @GetMapping("/{sessionId}/owner-invitations")
    public ResponseEntity<ApiResponse<List<OwnerTradeInvitationService.InvitationView>>> list(@PathVariable("sessionId") long sessionId){
        return call(()->service.list(sessionId));
    }
    @PostMapping("/{sessionId}/owner-invitations")
    public ResponseEntity<ApiResponse<OwnerTradeInvitationService.InvitationView>> create(@PathVariable("sessionId") long sessionId,
            @RequestBody OwnerTradeInvitationService.CreateInput input){return call(()->service.create(sessionId,input));}
    @PostMapping("/{sessionId}/owner-invitations/{invitationId}/revoke")
    public ResponseEntity<ApiResponse<OwnerTradeInvitationService.InvitationView>> revoke(@PathVariable("sessionId") long sessionId,
            @PathVariable("invitationId") String invitationId){return call(()->service.revoke(sessionId,invitationId));}
    @PostMapping("/external/owner-invitations/exchange")
    public ResponseEntity<ApiResponse<OwnerTradeInvitationService.ExchangeReceipt>> exchange(@RequestBody OwnerTradeInvitationService.ExchangeInput input){
        return call(()->service.exchange(input));
    }
    private static <T> ResponseEntity<ApiResponse<T>> call(Supplier<T> action){
        try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Referrer-Policy","no-referrer").body(ApiResponse.ok(action.get()));}
        catch(AuthzException denial){
            return ResponseEntity.status(denial.code().httpStatus()).cacheControl(CacheControl.noStore()).header("Referrer-Policy","no-referrer")
                    .body(ApiResponse.fail(denial.code().name(),"无法核验本次正式卖方邀请或参与能力"));
        }
    }
}
