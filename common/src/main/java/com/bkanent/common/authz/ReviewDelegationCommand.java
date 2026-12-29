package com.bkanent.common.authz;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.io.Serializable;
import java.time.Instant;
import java.util.*;

/** 两个明确动作的同一原JSON；拒绝任何自报身份、额外字段、重复字段及不明确批准。 */
public final class ReviewDelegationCommand {
    private ReviewDelegationCommand(){}
    public sealed interface Input permits Prepare,Confirm {String requestId();long expectedContextRevision();}
    public record Action(String description,long ownerActorId,Instant dueAt){}
    public record Prepare(String requestId,long expectedContextRevision,long expectedMatterVersion,int expectedDiagnosisRevision,
                          List<Action> actions) implements Input{}
    public record Confirm(String requestId,long expectedContextRevision,String prepareRequestId,int expectedPlanVersion,
                          String parameterHash,boolean approved) implements Input{}
    public static Input parse(ObjectMapper mapper,String operation,byte[] body){
        try{
            if(body==null||body.length==0||body.length>ReviewScopedDelegation.MAX_BODY)throw invalid();
            var node=mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            if(ReviewScopedDelegation.WRITE.equals(operation)){
                exact(node,Set.of("requestId","expectedContextRevision","expectedMatterVersion","expectedDiagnosisRevision","actions"));
                var items=node.path("actions");if(!items.isArray()||items.isEmpty()||items.size()>12)throw invalid();
                var actions=new ArrayList<Action>();
                for(var a:items){
                    exact(a,Set.of("description","ownerActorId","dueAt"));
                    String description=text(a,"description");if(description.strip().length()>500||description.isBlank())throw invalid();
                    actions.add(new Action(description,positive(a,"ownerActorId"),Instant.parse(text(a,"dueAt"))));
                }
                return new Prepare(id(node,"requestId"),positive(node,"expectedContextRevision"),positive(node,"expectedMatterVersion"),
                        intValue(node,"expectedDiagnosisRevision"),List.copyOf(actions));
            }
            if(ReviewScopedDelegation.CONFIRM.equals(operation)){
                exact(node,Set.of("requestId","expectedContextRevision","prepareRequestId","expectedPlanVersion","parameterHash","approved"));
                if(!node.path("approved").isBoolean()||!node.path("approved").booleanValue())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                String request=id(node,"requestId"),prepare=id(node,"prepareRequestId"),hash=text(node,"parameterHash");
                if(request.equals(prepare)||!hash.matches("[0-9a-f]{64}"))throw invalid();
                return new Confirm(request,positive(node,"expectedContextRevision"),prepare,intValue(node,"expectedPlanVersion"),hash,true);
            }
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }catch(AuthzException denied){throw denied;}catch(Exception invalid){throw invalid();}
    }
    private static void exact(JsonNode object,Set<String> fields){
        if(object==null||!object.isObject()||object.size()!=fields.size()||!fields.stream().allMatch(object::hasNonNull))throw invalid();
    }
    private static String text(JsonNode n,String key){var v=n.path(key);if(!v.isTextual()||v.textValue().isBlank())throw invalid();return v.textValue();}
    private static String id(JsonNode n,String key){String value=text(n,key);if(!value.matches("[A-Za-z0-9._:-]{1,128}"))throw invalid();return value;}
    private static long positive(JsonNode n,String key){var v=n.path(key);if(!v.isIntegralNumber()||!v.canConvertToLong()||v.longValue()<1)throw invalid();return v.longValue();}
    private static int intValue(JsonNode n,String key){long value=positive(n,key);if(value>Integer.MAX_VALUE)throw invalid();return (int)value;}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
