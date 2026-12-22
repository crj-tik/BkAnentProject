package com.bkanent.marketing.campaign;

import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static com.bkanent.marketing.campaign.PublicationApplicationV2.*;

/** 只确认站内目标与本人确切正文许可，不是申请成功后的发布执行接口。 */
@RestController
@ConditionalOnProperty(name="marketing.publication.application-v2.enabled",havingValue="true")
public class PublicationApplicationAuthorityController {
    private final PublicationApplicationV2 authority;
    public PublicationApplicationAuthorityController(PublicationApplicationV2 authority){this.authority=authority;}

    @PutMapping(TARGET+"/{department}/v2-application-targets/{target}/confirmation")
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public ResponseEntity<ApiResponse<Map<String,String>>> confirmTarget(@PathVariable("department") long department,
            @PathVariable("target") String target,@RequestBody JsonNode input){
        if(department<1||input==null||!input.isObject()||input.size()!=1||!input.path("confirm").isBoolean()
                ||!input.path("confirm").booleanValue())throw invalid();
        authority.confirmTarget(department,uuid(target).toString());
        return ok(Map.of("targetRef",target,"status","INTERNAL_CONFIRMED"));
    }
    @GetMapping(BODY+"/{draft}/application-bodies/{revision}/{hash}")
    public ResponseEntity<ApiResponse<Map<String,String>>> ownBody(@PathVariable("draft") String draft,
            @PathVariable("revision") long revision,@PathVariable("hash") String hash){
        if(!draft.startsWith("mwd-")||revision<1||!hash.matches("[a-f0-9]{64}"))throw invalid();
        uuid(draft.substring(4));
        var proof=authority.ownBody(draft,revision,hash);
        return ok(Map.of("bodyWorkUuid",proof.id(),"bodyVersion","1","bodySha256",proof.hash()));
    }
    @PutMapping(BODY+"/application-body-grants/{work}/requests/{request}")
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public ResponseEntity<ApiResponse<Map<String,String>>> issueBody(@PathVariable("work") String work,
            @PathVariable("request") String request,@RequestBody JsonNode input){
        var keys=Set.of("granteeUserId","channel","expiresAt","purposeNote");
        if(input==null||!input.isObject()||!input.path("granteeUserId").isTextual()||!input.path("channel").isTextual())throw invalid();
        for(var i=input.fieldNames();i.hasNext();)if(!keys.contains(i.next()))throw invalid();
        var expires=input.path("expiresAt");var note=input.path("purposeNote");var recipient=input.path("granteeUserId").textValue();
        if(!recipient.matches("[1-9][0-9]{0,18}")||(!expires.isNull()&&!expires.isMissingNode()&&!expires.isTextual())
                ||(!note.isNull()&&!note.isMissingNode()&&!note.isTextual()))throw invalid();
        try{
            var grant=authority.issueBody(uuid(work).toString(),uuid(request).toString(),Long.parseLong(recipient),
                input.path("channel").textValue(),expires.isTextual()?Instant.parse(expires.textValue()):null,note.textValue());
            return ok(Map.of("grantId",grant.toString()));
        }catch(java.time.DateTimeException|NumberFormatException bad){throw invalid();}
    }
    @PutMapping(BODY+"/application-body-grants/{work}/{grant}/revocation")
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public ResponseEntity<ApiResponse<Map<String,String>>> revokeBody(@PathVariable("work") String work,@PathVariable("grant") String grant){
        return ok(Map.of("grantId",uuid(grant).toString(),"revokedAt",authority.revokeBody(uuid(work).toString(),grant).toString()));
    }
    private static <T> ResponseEntity<ApiResponse<T>> ok(T data){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(data));}
}
