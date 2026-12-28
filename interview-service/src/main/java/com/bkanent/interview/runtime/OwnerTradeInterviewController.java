package com.bkanent.interview.runtime;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.interview.service.OwnerTradeInterviewService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.function.Supplier;

@RestController
@RequestMapping("/interviews")
public class OwnerTradeInterviewController {
    private final OwnerTradeInterviewService service;
    public OwnerTradeInterviewController(OwnerTradeInterviewService service){this.service=service;}

    @PostMapping("/owner-trade/eligibility")
    public ResponseEntity<ApiResponse<OwnerTradeInterviewService.Eligibility>> eligibility(
            @RequestBody OwnerTradeInterviewService.TradeInput input){return call(()->service.eligibility(input));}
    @PostMapping("/owner-trade/open")
    public ResponseEntity<ApiResponse<java.util.Map<String,Object>>> open(
            @RequestBody OwnerTradeInterviewService.OpenInput input){return call(()->service.open(input));}
    @GetMapping("/{sessionId}/owner-trade")
    public ResponseEntity<ApiResponse<OwnerTradeInterviewService.BindingView>> read(@PathVariable("sessionId") long sessionId){
        return call(()->service.read(sessionId));
    }

    private static <T> ResponseEntity<ApiResponse<T>> call(Supplier<T> action){
        try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(action.get()));}
        catch(AuthzException denial){
            return ResponseEntity.status(denial.code().httpStatus()).cacheControl(CacheControl.noStore())
                    .body(ApiResponse.fail(denial.code().name(),"无法核验本次正式卖方原成交资格"));
        }
    }
}
