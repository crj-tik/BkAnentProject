package com.bkanent.agent.studio;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.model.ApiResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.function.Function;

/** 现行对话Work内的两个人工明确操作；原专业工作台HTTP入口仍各自独立。 */
@RestController
@RequestMapping("/agent/studio/v1/works/{workId}")
public final class StudioReviewDelegationController {
    private final StudioIdentity identity;
    private final StudioReviewDelegationService service;
    public StudioReviewDelegationController(StudioIdentity identity,StudioReviewDelegationService service){this.identity=identity;this.service=service;}
    /** 回读本人指定的待核对象，不是复盘详情或当前业务授权。 */
    @GetMapping("/review-selection")
    public ApiResponse<Map<String,Object>> selection(@PathVariable("workId") String workId,HttpServletResponse response){
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
        String owner=identity.owner();var result=service.selection(owner,workId);
        if(!owner.equals(identity.owner()))throw StudioException.missing();return ApiResponse.ok(result);
    }
    @GetMapping("/review-plans/{reviewId}/delegation")
    public ApiResponse<Map<String,Object>> delegation(@PathVariable("workId") String workId,@PathVariable("reviewId") String reviewId,HttpServletResponse response){
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
        String owner=identity.owner();var result=service.availability(owner,workId,reviewId);
        if(!owner.equals(identity.owner()))throw StudioException.missing();return ApiResponse.ok(result);
    }
    @PostMapping(value="/review-plans/{reviewId}/prepare",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<Map<String,Object>> prepare(@PathVariable("workId") String workId,@PathVariable("reviewId") String reviewId,@RequestBody byte[] body,HttpServletResponse response){
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
        return actual(owner->service.prepare(owner,workId,reviewId,body));
    }
    @PostMapping(value="/review-plans/{reviewId}/confirm",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<Map<String,Object>> confirm(@PathVariable("workId") String workId,@PathVariable("reviewId") String reviewId,@RequestBody byte[] body,HttpServletResponse response){
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
        return actual(owner->service.confirm(owner,workId,reviewId,body));
    }
    private ApiResponse<Map<String,Object>> actual(Function<String,Map<String,Object>> action){
        String owner=identity.owner();var result=action.apply(owner);
        // 执行后签名范围已缩为单一业务操作，仍重新核对实际登录主体，不把原Work读码重新扩大到委托范围。
        if(!owner.equals(String.valueOf(identity.authenticated().userId())))throw StudioException.missing();
        var entry=AgentAuthorizationScope.current();if(entry==null)throw StudioException.missing();entry.requireActor(owner);
        return ApiResponse.ok(result);
    }
}
