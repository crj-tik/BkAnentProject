package com.bkanent.customer.controller;
import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerOwnerContactService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/customers/listings/{listingId}/shared-owner-contact")
public class CustomerOwnerContactController {
    private final CustomerOwnerContactService shared;
    public CustomerOwnerContactController(CustomerOwnerContactService shared){this.shared=shared;}
    @GetMapping
    public ResponseEntity<ApiResponse<CustomerOwnerContactService.View>> read(@PathVariable("listingId") long listingId){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(shared.read(listingId)));
    }
    @PutMapping
    public ResponseEntity<ApiResponse<CustomerOwnerContactService.Receipt>> correct(@PathVariable("listingId") long listingId,@RequestBody JsonNode input){
        // 要求字段全给，避免省略导致隐式清除；姓名不属于共享联系方式写入。
        if(input==null||!input.isObject()||input.size()!=5||!input.has("requestId")||!input.has("expectedPersonVersion")
                    ||!input.has("bindingRef")||!input.has("mobile")||!input.has("wechatNo"))throw invalid();
        if(!input.get("requestId").isTextual()||!input.get("bindingRef").isTextual())throw invalid();
        JsonNode v=input.get("expectedPersonVersion");
        if(!v.isIntegralNumber()&&!v.isTextual())throw invalid();
        final long version;
        try{if(!v.asText().matches("[1-9][0-9]{0,18}"))throw invalid();version=Long.parseLong(v.asText());}
        catch(NumberFormatException failure){throw invalid();}
        var receipt=shared.correct(listingId,new CustomerOwnerContactService.Command(input.get("requestId").textValue(),version,
                input.get("bindingRef").textValue(),text(input.get("mobile")),text(input.get("wechatNo"))));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt));
    }
    private static String text(JsonNode node){if(node.isNull())return null;if(!node.isTextual())throw invalid();return node.textValue();}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
