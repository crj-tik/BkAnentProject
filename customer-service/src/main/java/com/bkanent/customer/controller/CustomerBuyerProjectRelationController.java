package com.bkanent.customer.controller;

import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerBuyerProjectRelationService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/customers/buyer-project-relations")
public class CustomerBuyerProjectRelationController {
    private final CustomerBuyerProjectRelationService relations;
    public CustomerBuyerProjectRelationController(CustomerBuyerProjectRelationService relations){this.relations=relations;}

    @GetMapping
    public ResponseEntity<ApiResponse<List<CustomerBuyerProjectRelationService.View>>> list(@RequestParam(name="sourceProfileId",required=false) Long sourceProfileId){
        return noStore(relations.list(sourceProfileId));
    }
    @GetMapping("/{relationId}")
    public ResponseEntity<ApiResponse<CustomerBuyerProjectRelationService.View>> read(@PathVariable("relationId") long relation){
        return noStore(relations.get(relation));
    }
    @PutMapping("/{relationId}/transfer")
    public ResponseEntity<ApiResponse<CustomerBuyerProjectRelationService.Receipt>> transfer(@PathVariable("relationId") long relation,@RequestBody JsonNode input){
        // 身份、原店与当前关系在服务端核对，不允许提交原source、公司、broker或首位字段。
        if(input==null||!input.isObject()||input.size()!=4||!input.has("requestId")||!input.has("expectedRelationVersion")
                ||!input.has("bindingRef")||!input.has("targetUserId")||!input.get("requestId").isTextual()
                ||!input.get("bindingRef").isTextual())throw invalid();
        return noStore(relations.transfer(relation,new CustomerBuyerProjectRelationService.Command(input.get("requestId").textValue(),
                positive(input.get("expectedRelationVersion")),input.get("bindingRef").textValue(),positive(input.get("targetUserId")))));
    }
    private static long positive(JsonNode value){
        if(value==null||!value.isTextual()&&!value.isIntegralNumber()||!value.asText().matches("[1-9][0-9]{0,18}"))throw invalid();
        try{return Long.parseLong(value.asText());}catch(NumberFormatException bad){throw invalid();}
    }
    private static <T> ResponseEntity<ApiResponse<T>> noStore(T v){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(v));
    }
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
