package com.bkanent.agent.studio;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** V3 精确映射原鉴权结果；已拒绝或过期不能当成服务暂不可用，旧 V2 入口不改变。 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes={StudioConversationController.class,StudioConversationCommandController.class,
        StudioConversationEventController.class,StudioConversationRecommendationController.class,
        StudioViewingSelectionController.class,StudioViewingHumanSelectionController.class,StudioMarketingGenerationController.class, StudioMarketingDraftController.class})
public class StudioV3AuthorizationAdvice {
    @ExceptionHandler(AuthzException.class)
    public ResponseEntity<ApiResponse<Void>> authorization(AuthzException denied){
        var code=denied.code();String message=switch(code.httpStatus()){
            case 400 -> "请求格式无效，请核对本次选择。";
            case 401 -> "登录授权已失效，请重新登录。";
            case 403 -> "当前身份没有办理此项操作的权限。";
            case 409 -> "原请求范围或授权版本发生变化，请核对原单。";
            default -> "当前无法核实授权，未办理。";
        };
        return ResponseEntity.status(code.httpStatus()).cacheControl(org.springframework.http.CacheControl.noStore())
                .body(ApiResponse.fail(code.name(),message));
    }
}
