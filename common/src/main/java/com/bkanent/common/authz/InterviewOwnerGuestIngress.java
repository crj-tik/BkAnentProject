package com.bkanent.common.authz;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/** 外部卖方受限入口；仅匹配原始路径，不将访谈凭证解释成系统用户或旧票。 */
public final class InterviewOwnerGuestIngress {
    private InterviewOwnerGuestIngress() {}
    public static final String ROOT="/interviews/external";
    public static final String EXCHANGE=ROOT+"/owner-invitations/exchange";
    public static final String SESSION_ROOT=ROOT+"/owner-sessions/";
    public static final String RESPOND_CREDENTIAL="X-Interview-Respond-Credential";
    public static final int MAX_BODY_BYTES=65_536;
    private static final ObjectMapper JSON=JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern SECRET_SHAPE=Pattern.compile("(?:oi1_|or1_)[A-Za-z0-9_-]{43}");
    private static final Pattern SESSION=Pattern.compile("^"+SESSION_ROOT+
            "([1-9][0-9]{0,18})/(current|turns|replies/([0-9a-f-]{36}))$");
    public enum Entry { EXCHANGE,CURRENT,TURN,REPLY }
    public static Entry match(String method,String rawPath) {
        if("POST".equals(method)&&EXCHANGE.equals(rawPath))return Entry.EXCHANGE;
        if(rawPath==null)return null;
        var m=SESSION.matcher(rawPath);
        if(!m.matches())return null;
        try{
            if(Long.parseLong(m.group(1))<=0)return null;
            return switch(m.group(2)){
                case "current" -> "GET".equals(method)?Entry.CURRENT:null;
                case "turns" -> "POST".equals(method)?Entry.TURN:null;
                default -> "GET".equals(method)&&canonicalRequestId(m.group(3))?Entry.REPLY:null;
            };
        }catch(IllegalArgumentException invalid){return null;}
    }
    public static boolean externalNamespace(String path){
        return path!=null&&(path.equals(ROOT)||path.startsWith(ROOT+"/")||path.startsWith(ROOT+";"));
    }
    /** 新版独立凭证禁止误入任何URL位置，包括普通路径、任意查询名/值和一次百分号编码。 */
    public static boolean credentialInUrl(String rawPath,String rawQuery){
        return credentialComponent(rawPath)||credentialComponent(rawQuery);
    }
    private static boolean credentialComponent(String raw){
        if(raw==null)return false;
        if(SECRET_SHAPE.matcher(raw).find())return true;
        if(raw.indexOf('%')<0)return false;
        // 只做一次百分号还原；即使其他参数编码畸形，也不会漏掉同一URL的合法凭证形状。
        var decoded=new StringBuilder(raw.length());
        for(int i=0;i<raw.length();i++){
            char c=raw.charAt(i);
            if(c=='%'&&i+2<raw.length()){
                int hi=Character.digit(raw.charAt(i+1),16),lo=Character.digit(raw.charAt(i+2),16);
                if(hi>=0&&lo>=0){decoded.append((char)(hi*16+lo));i+=2;continue;}
            }
            decoded.append(c);
        }
        return SECRET_SHAPE.matcher(decoded).find();
    }
    public static boolean credentialQuery(String raw){
        if(raw==null)return false;
        try{
            for(String pair:raw.split("&",-1)){
                String name=URLDecoder.decode(pair.split("=",2)[0],StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                if(name.equals("exchangeref")||name.equals("respondcredential")||name.equals("guestcredential")
                        ||name.equals(RESPOND_CREDENTIAL.toLowerCase(Locale.ROOT)))return true;
            }
            return false;
        }catch(IllegalArgumentException invalid){return true;}
    }
    public static boolean canonicalRequestId(String id){
        try{return id!=null&&UUID.fromString(id).toString().equals(id);}
        catch(IllegalArgumentException invalid){return false;}
    }
    /** 严格校验窄JSON，错误不含输入；核心仍需权威核验摘要、场次、用途、时效与幂等。 */
    public static boolean validBody(Entry entry,byte[] bytes,String requestId){
        if(entry==null||bytes==null||bytes.length>MAX_BODY_BYTES)return false;
        if(entry==Entry.CURRENT||entry==Entry.REPLY)return bytes.length==0&&requestId==null;
        if(bytes.length==0)return false;
        try{
            var node=JSON.readTree(bytes);
            if(node==null||!node.isObject()||node.size()!=2)return false;
            if(entry==Entry.EXCHANGE){
                var session=node.get("sessionId");var secret=node.get("exchangeRef");
                if(session==null||!(session.isIntegralNumber()||session.isTextual())||secret==null
                        ||!secret.isTextual()||!secret.asText().matches("oi1_[A-Za-z0-9_-]{43}")||requestId!=null)return false;
                String numeric=session.asText();
                return numeric.matches("[1-9][0-9]{0,18}")&&Long.parseLong(numeric)>0;
            }
            var content=node.get("content");var id=node.get("idempotencyKey");
            return content!=null&&content.isTextual()&&!content.asText().isBlank()&&content.asText().length()<=4000
                    &&!SECRET_SHAPE.matcher(content.asText()).find()&&id!=null&&id.isTextual()
                    &&canonicalRequestId(id.asText())&&(requestId==null||requestId.equals(id.asText()));
        }catch(Exception invalid){return false;}
    }
    /** 禁止任何平台凭证和伪造的用户/服务上下文。 */
    public static boolean conflictingHeader(String name){
        if(name==null)return false;
        String n=name.toLowerCase(Locale.ROOT);
        return n.equals("authorization")||n.equals("proxy-authorization")||n.equals("cookie")
                ||n.equals("x-ticket")||n.equals("x-user-id")||n.equals("x-actor-id")
                ||n.equals("x-session-id")||n.equals("x-run-id")||n.equals("x-business-admin")
                ||n.equals("x-permission-revision")||n.equals("x-credential-epoch")
                ||n.startsWith("x-bkanent-")||n.startsWith("x-authenticated-")||n.startsWith("x-a2a-")
                ||n.startsWith("x-authz-")||n.startsWith("x-authorization-")
                ||n.startsWith("x-interview-")&&!RESPOND_CREDENTIAL.equalsIgnoreCase(name);
    }
    public static boolean requiresCredential(Entry entry){return entry!=Entry.EXCHANGE;}
    public static boolean validCredential(String value){return value!=null&&value.matches("or1_[A-Za-z0-9_-]{43}");}
    /** 未声明的客户端元数据不传入业务服务。 */
    public static boolean forwardHeader(String name){
        return name!=null&&switch(name.toLowerCase(Locale.ROOT)){
            case "accept","content-type","content-length","x-interview-respond-credential","x-req-id" -> true;
            default -> false;
        };
    }
}
