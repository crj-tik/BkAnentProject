package com.bkanent.interview.runtime;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.interview.engine.Sanitizer;
import com.bkanent.interview.entity.InterviewSessionEntity;
import com.bkanent.interview.mapper.InterviewSessionMapper;
import com.bkanent.interview.service.InterviewPrepService;
import com.bkanent.interview.service.OwnerTradeInvitationService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.*;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 匿名正式业主链接持有人仅有本场受限RESPOND，不继承平台USER的READ或管理能力。 */
@RestController
@RequestMapping("/interviews/external/owner-sessions/{sessionId}")
public final class OwnerTradeRespondController {
    public static final String HEADER="X-Interview-Respond-Credential";
    public static final int MAX_CONTENT=4000;
    private final ObjectProvider<OwnerTradeInvitationService> providers;
    private final InterviewSessionMapper sessions;
    private final InterviewPrepService prep;
    private final InterviewTurnReceiptService receipts;

    public OwnerTradeRespondController(ObjectProvider<OwnerTradeInvitationService> providers,InterviewSessionMapper sessions,
                                       InterviewPrepService prep,InterviewTurnReceiptService receipts) {
        this.providers=providers;this.sessions=sessions;this.prep=prep;this.receipts=receipts;
    }
    private record Admission(OwnerTradeInvitationService invitations,OwnerTradeInvitationService.RespondLease lease) { }
    private static final class Rejected extends RuntimeException {
        private final int status;private final String code;
        Rejected(int status,String code){this.status=status;this.code=code;}
    }
    private static final Set<String> STATES=Set.of("DRAFT","QUESTIONS_CONFIRMED","IN_PROGRESS","CLOSING_LOCKED","COLLECT_PENDING","ARCHIVED");
    private Admission admit(String rawSession,String credential){
        long id;
        try { id=Long.parseLong(rawSession);if(id<=0||!Long.toString(id).equals(rawSession))throw new IllegalArgumentException(); }
        catch(RuntimeException invalid){throw new Rejected(400,"INTERVIEW_REQUEST_ID_INVALID");}
        if(credential==null||!credential.matches("or1_[A-Za-z0-9_-]{43}"))throw new Rejected(401,"INTERVIEW_INVALID_CREDENTIAL");
        var invitations=providers.getIfAvailable();
        if(invitations==null)throw new Rejected(503,"INTERVIEW_AUTHORIZATION_UNAVAILABLE");
        var lease=invitations.validate(id,credential);
        if(lease==null||lease.sessionId()!=id)throw new Rejected(403,"INTERVIEW_AUTHORIZATION_DENIED");
        invitations.requireCurrent(lease);
        return new Admission(invitations,lease);
    }
    private InterviewSessionEntity scene(Admission a){
        var session=sessions.selectById(a.lease().sessionId());
        if(session==null||!"OWNER_TRADE".equals(session.getEntrySource())||!STATES.contains(session.getStatus()))
            throw new Rejected(403,"INTERVIEW_AUTHORIZATION_DENIED");
        return session;
    }
    private static HttpHeaders headers(){
        var h=new HttpHeaders();h.setCacheControl("no-store, no-cache, must-revalidate");
        h.setPragma("no-cache");h.setExpires(0);h.set("Referrer-Policy","no-referrer");return h;
    }
    private static <T> ResponseEntity<ApiResponse<T>> success(T value){
        return ResponseEntity.ok().headers(headers()).body(ApiResponse.ok(value));
    }
    private static <T> ResponseEntity<ApiResponse<T>> failure(int status,String code){
        return ResponseEntity.status(status).headers(headers()).body(ApiResponse.fail(code,"当前外部访谈操作不可用"));
    }
    private static Rejected translate(RuntimeException ex){
        if(ex instanceof Rejected r)return r;
        if(ex instanceof AuthzException a)return new Rejected(a.code().httpStatus(),"INTERVIEW_AUTHORIZATION_DENIED");
        if(ex instanceof InterviewTurnReceiptService.Conflict)return new Rejected(409,"INTERVIEW_TURN_REQUEST_CONFLICT");
        return new Rejected(503,"INTERVIEW_TURN_OUTCOME_UNKNOWN");
    }
    private static boolean canRespond(InterviewSessionEntity session){
        return InterviewSessionStateMachine.IN_PROGRESS.equals(session.getStatus())&&!Integer.valueOf(1).equals(session.getClosingLocked());
    }

    /** 当前问题与状态最小投影；不含案主身份、交易、原始题单、逐字稿或其他主体回复。 */
    @GetMapping("/current")
    public ResponseEntity<ApiResponse<Map<String,Object>>> current(@PathVariable("sessionId") String sessionId,
                  @RequestHeader(value=HEADER,required=false) String credential){
        try{
            var a=admit(sessionId,credential);var s=scene(a);boolean available=canRespond(s);
            String question=null;
            if(available){var q=prep.currentQuestion(s.getCaseId());
                if(q!=null)question=Sanitizer.sanitize(q.getContent(),prep.knownPrivateTranscriptValues(s.getCaseId())).sanitizedText();}
            a.invitations().requireCurrent(a.lease());
            var data=new LinkedHashMap<String,Object>();
            data.put("sessionId",sessionId);data.put("status",s.getStatus());data.put("currentQuestion",question);data.put("canRespond",available);
            data.put("identityAssurance","LINK_HOLDER_NOT_IDENTITY_VERIFIED");
            return success(data);
        }catch(RuntimeException ex){var r=translate(ex);return failure(r.status,r.code);}
    }

    @GetMapping("/replies/{reqId}")
    public ResponseEntity<ApiResponse<Map<String,Object>>> reply(@PathVariable("sessionId") String sessionId,
            @PathVariable("reqId") String key,@RequestHeader(value=HEADER,required=false) String credential){
        try{
            var a=admit(sessionId,credential);scene(a);
            if(!InterviewTurnReceiptService.canonicalUuid(key))throw new Rejected(400,"INTERVIEW_REQUEST_ID_INVALID");
            var receipt=receipts.readExternal(a.invitations(),a.lease(),key);
            if(receipt==null)throw new Rejected(404,"INTERVIEW_REPLY_NOT_FOUND");
            a.invitations().requireCurrent(a.lease());
            return success(receipt.publicView());
        }catch(RuntimeException ex){var r=translate(ex);return failure(r.status,r.code);}
    }

    @PostMapping(value="/turns",produces="text/event-stream;charset=UTF-8")
    public ResponseEntity<Flux<ServerSentEvent<String>>> turn(@PathVariable("sessionId") String sessionId,
            @RequestHeader(value=HEADER,required=false) String credential,
            @RequestHeader(value="x-req-id",required=false) String requestId,@RequestBody JsonNode body){
        try{
            var a=admit(sessionId,credential);scene(a);
            if(body==null||!body.isObject()||body.size()!=2||!body.path("content").isTextual()||!body.path("idempotencyKey").isTextual())
                throw new Rejected(400,"INTERVIEW_REQUEST_ID_INVALID");
            String key=body.path("idempotencyKey").textValue(),content=body.path("content").textValue();
            if(!InterviewTurnReceiptService.canonicalUuid(key)||(requestId!=null&&!key.equals(requestId))
                    ||content.isBlank()||content.length()>MAX_CONTENT||Sanitizer.containsCredentialShape(content))
                throw new Rejected(400,"INTERVIEW_REQUEST_ID_INVALID");
            var receipt=receipts.submitExternal(a.invitations(),a.lease(),key,content);
            a.invitations().requireCurrent(a.lease());
            Flux<String> message=switch(receipt.status()){
                case WAIT,COMPLETED -> Boolean.TRUE.equals(receipt.closed())?Flux.just(receipt.reply(),"[CLOSED]"):Flux.just(receipt.reply());
                case PROCESSING -> null;
                case FAILED,OUTCOME_UNKNOWN -> null;
            };
            if(message==null){
                String code=receipt.status()==InterviewTurnReceiptService.Status.PROCESSING?"INTERVIEW_TURN_PROCESSING":receipt.errorCode();
                return sse(200,error(code==null?"INTERVIEW_TURN_OUTCOME_UNKNOWN":code));
            }
            // 延迟SSE订阅及每个播出片段再次核验当前有效关系，撤票后不再播出旧正文。
            Flux<ServerSentEvent<String>> stream=message.concatMap(text->Flux.defer(()->{
                a.invitations().requireCurrent(a.lease());
                return Flux.just(ServerSentEvent.<String>builder().event("message").data(text).build());
            })).onErrorResume(ex->error("INTERVIEW_AUTHORIZATION_DENIED"));
            return sse(200,stream);
        }catch(RuntimeException ex){var r=translate(ex);return sse(r.status,error(r.code));}
    }
    private static ResponseEntity<Flux<ServerSentEvent<String>>> sse(int status,Flux<ServerSentEvent<String>> body){
        return ResponseEntity.status(status).headers(headers()).contentType(new MediaType("text","event-stream",java.nio.charset.StandardCharsets.UTF_8)).body(body);
    }
    private static Flux<ServerSentEvent<String>> error(String code){
        return Flux.just(ServerSentEvent.<String>builder().event("error").data(code).build());
    }
}
