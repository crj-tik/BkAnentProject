package com.bkanent.businessreview.experience;

import com.bkanent.common.model.ApiResponse;
import static com.bkanent.businessreview.experience.ExperienceModel.*;
import com.bkanent.common.authz.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.function.Supplier;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 复用复盘服务签名入口；没有来源适配器时即便开启也拒绝业务读取。 */
@RestController
@RequestMapping("/platform-operations/reviews/experiences/v1")
public class ExperienceController {
    private final Supplier<ExperienceService> services;
    @Autowired public ExperienceController(ObjectProvider<ExperienceService> services){this.services=services::getIfAvailable;}
    public ExperienceController(ExperienceService service){this.services=()->service;}
    private ExperienceService service(String operation){
        // 默认未启用仍明确反馈不可用；授权不足先拒，绝不把空列表冒充实际经验来源。
        AuthzRequestScope.requireOperation(operation);
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if(company==null||company<=0)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var service=services.get();if(service==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return service;
    }
    @GetMapping public ResponseEntity<ApiResponse<ThemePage>> themes(@RequestParam(name="query",required=false)String query,
           @RequestParam(name="before",required=false)String before,@RequestParam(name="limit",defaultValue="20")int limit){
        return ok(service(READ).search(query,before,limit));
    }
    @GetMapping("/deliveries/{deliveryId}/feedback")
    public ResponseEntity<ApiResponse<FeedbackView>> feedback(@PathVariable("deliveryId")String delivery){
        return ok(service(FEEDBACK).feedback(delivery));
    }
    @PostMapping("/deliveries/{deliveryId}/feedback")
    public ResponseEntity<ApiResponse<FeedbackView>> feedback(@PathVariable("deliveryId")String delivery,@RequestBody FeedbackRequest req){
        return ok(service(FEEDBACK).feedback(delivery,req));
    }
    @PostMapping("/themes/{themeId}/revisions/{revision}/review")
    public ResponseEntity<ApiResponse<GovernanceReceipt>> review(@PathVariable("themeId")String theme,@PathVariable("revision")long revision,@RequestBody ReviewRequest req){
        if(req==null||!theme.equals(req.themeId())||revision!=req.revision())
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.INVALID_ARGUMENT);
        return ok(service(REVIEW).review(req));
    }
    private static <T> ResponseEntity<ApiResponse<T>> ok(T v){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(v));}
}
