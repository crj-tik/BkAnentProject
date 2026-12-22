package com.bkanent.common.authz;

import java.util.UUID;
import java.util.regex.Pattern;

/** 现有签名运行 ID 的专用站内分支；语法不是证明，实际使用仍要核原稿、原房源与中央生效。 */
public record HrHandoffStoreContinuation(UUID caseRef,long caseVersion,long listing,long listingVersion,UUID originalDraft,String nonce) {
    public static final String SWITCH="handoff.hr-rehearsal.store-continuation-enabled";
    private static final String PREFIX="h47.";
    private static final Pattern WIRE=Pattern.compile(
        "^h47\\.([0-9a-f]{32})\\.([1-9a-z][0-9a-z]{0,12})\\.([1-9a-z][0-9a-z]{0,12})\\.(0|[1-9a-z][0-9a-z]{0,12})\\.([0-9a-f]{32})\\.([0-9a-f]{12})$");
    public HrHandoffStoreContinuation {
        if(caseRef==null||caseRef.equals(new UUID(0,0))||originalDraft==null||originalDraft.equals(new UUID(0,0))
                ||caseVersion<1||listing<1||listingVersion<0||nonce==null||!nonce.matches("[0-9a-f]{12}"))throw invalid();
    }
    public static boolean reserved(String run){return run!=null&&run.startsWith(PREFIX);}
    public static HrHandoffStoreContinuation parse(String run) {
        if(!reserved(run))return null;
        var bits=WIRE.matcher(run);
        if(!bits.matches())throw invalid();
        try{return new HrHandoffStoreContinuation(uuid(bits.group(1)),Long.parseLong(bits.group(2),36),
                Long.parseLong(bits.group(3),36),Long.parseLong(bits.group(4),36),uuid(bits.group(5)),bits.group(6));}
        catch(IllegalArgumentException malformed){throw invalid();}
    }
    private static UUID uuid(String s){
        return UUID.fromString(s.substring(0,8)+"-"+s.substring(8,12)+"-"+s.substring(12,16)+"-"+s.substring(16,20)+"-"+s.substring(20));
    }
    public String originalContentId(){return "mwd-"+originalDraft;}
    public String run(){return PREFIX+caseRef.toString().replace("-","")+"."+Long.toString(caseVersion,36)+"."
            +Long.toString(listing,36)+"."+Long.toString(listingVersion,36)+"."+originalDraft.toString().replace("-","")+"."+nonce;}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
