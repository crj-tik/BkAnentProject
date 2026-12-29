package com.bkanent.agent.client;

import com.bkanent.common.agent.SkillSelection;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.listing.ListingRef;
import java.util.*;

/** 原明确比较技能保留两个用途；仅凭已发布结构分派，不凭模型自然语言或角色名称猜测。 */
public final class ListingComparisonPurpose {
    private ListingComparisonPurpose(){}
    public static String operation(SkillSelection skill,Map<String,Object> context){
        if(skill==null||!"listing-comparison".equals(skill.name()))return null;
        if(context==null)throw denied();
        boolean create=context.containsKey("listingRefs"),read=context.containsKey("reportId");
        if(create==read)throw denied();
        String purpose=create?"CREATE":"READ";
        if(context.containsKey("comparisonPurpose")&&!purpose.equals(context.get("comparisonPurpose")))throw denied();
        if(read){
            if(!(context.get("reportId") instanceof String id)||!id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))throw denied();
            return "compare.report.read.own";
        }
        if(!(context.get("listingRefs") instanceof List<?> refs)||refs.size()<2||refs.size()>6)throw denied();
        Set<ListingRef> seen=new HashSet<>();
        for(var raw:refs){
            if(!(raw instanceof Map<?,?> row))throw denied();
            Map<?,?> identity=row;
            if(row.containsKey("listingRef")){
                if(!(row.get("listingRef") instanceof Map<?,?> nested)||row.containsKey("sourceSystem")||row.containsKey("sourceId"))throw denied();
                identity=nested;
            }
            if(!(identity.get("sourceSystem") instanceof String source)||!(identity.get("sourceId") instanceof String id))throw denied();
            try{if(!seen.add(new ListingRef(source,id)))throw denied();}catch(IllegalArgumentException invalid){throw denied();}
            String revision=null;
            for(String key:List.of("revision","sourceRevision","expectedRevision"))if(row.containsKey(key)){
                if(!(row.get(key) instanceof String value)||value.isBlank()||value.length()>255||revision!=null&&!revision.equals(value))throw denied();
                revision=value;
            }
            if(revision==null||row.containsKey("contentHash")&&(!(row.get("contentHash") instanceof String hash)||!hash.matches("[a-f0-9]{64}")))throw denied();
        }
        return "compare.report.create";
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
