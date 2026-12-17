package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile(HandoffIsolatedAdminSupport.PROFILE)
@ConditionalOnProperty(prefix="handoff.rehearsal",name="administrator-enabled",havingValue="true")
public final class HandoffIsolatedAdminController {
    private final HandoffIsolatedAdminWorkflow workflow;
    HandoffIsolatedAdminController(HandoffIsolatedAdminWorkflow workflow) { this.workflow=workflow; }

    @PostMapping(path="/marketing/handoff/duty-verifications",consumes=MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<ApiResponse<Map<String,String>>> duty(@RequestBody byte[] body) {
        var request=command(body,MarketingHandoffIdentityCommand.Action.VERIFY_DUTY);
        workflow.duty(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(Map.of("state","DUTY_RECORDED")));
    }
    @PostMapping(path="/marketing/handoff/assignments",consumes=MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<ApiResponse<HandoffIsolatedAdminWorkflow.Result>> assign(@RequestBody byte[] body) {
        var request=command(body,MarketingHandoffIdentityCommand.Action.ASSIGN);
        var result=workflow.assign(request);
        return ResponseEntity.status("INCOMPLETE_INVENTORY".equals(result.state())?200:202)
                .cacheControl(CacheControl.noStore()).body(ApiResponse.ok(result));
    }
    private static MarketingHandoffIdentityCommand command(byte[] bytes,MarketingHandoffIdentityCommand.Action action) {
        if (bytes==null || bytes.length>1024) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var f=new String(bytes,StandardCharsets.US_ASCII).split("\\n",-1);
        if (f.length!=8 || !"marketing-handoff-registration-v1".equals(f[0]) || !action.name().equals(f[1]))
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        try {
            var result=new MarketingHandoffIdentityCommand(action,Long.parseLong(f[2]),Long.parseLong(f[3]),Long.parseLong(f[4]),
                    f[5],Instant.parse(f[6]),Instant.parse(f[7]));
            // 原 Gateway 签名的字节不得因 JSON/参数归一化而换内容。
            if (!Arrays.equals(bytes,result.ingressBody())) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            return result;
        } catch (IllegalArgumentException | java.time.DateTimeException failed) { throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    }
}
