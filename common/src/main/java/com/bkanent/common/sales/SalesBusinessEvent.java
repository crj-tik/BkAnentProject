package com.bkanent.common.sales;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.YearMonth;
import java.util.*;

/** 经营事件只触发已登记原月的事实回读；无金额、人员明文、原件、可调用票据或业务授权。 */
public final class SalesBusinessEvent {
    private SalesBusinessEvent(){}
    public static final int VERSION=1;
    public static final String TOPIC="bk-sales-business-events-v1";
    public static final String DOMAIN="listing-sales-business-event-v1";
    public enum Kind { SIGNED,SIGNING_CORRECTED,CANCELLED,TERMINATED,TRANSFER_COMPLETED,TRANSFER_VOIDED,COMMISSION_CONFIRMED,COMMISSION_REFUNDED,SOURCE_RECOVERED }
    public record Event(int contractVersion,String eventId,Kind kind,long companyId,String factRef,
                        List<String> months,List<String> routingKeys,long recordedAtMs,String keyId,String signature) implements Serializable {
        public Event {
            if(contractVersion!=VERSION||kind==null||companyId<=0||recordedAtMs<=0)throw invalid();
            uuid(factRef);uuid(eventId);
            if(!deterministicId(kind,factRef).equals(eventId)||months==null||routingKeys==null)throw invalid();
            months=List.copyOf(months);routingKeys=List.copyOf(routingKeys);
            if(months.isEmpty()||months.size()>2||!months.equals(months.stream().distinct().sorted().toList())
                    ||routingKeys.isEmpty()||routingKeys.size()>8||!routingKeys.equals(routingKeys.stream().distinct().sorted().toList())
                    ||!routingKeys.contains(companyRoute(companyId)))throw invalid();
            // 退款只能唤起单侧原完成月，不能沿旧资料覆盖未知路由广播整个公司各店。
            if(kind==Kind.COMMISSION_REFUNDED&&(months.size()!=1||routingKeys.size()!=3||routingKeys.contains(allStoresRoute(companyId))))throw invalid();
            for(var month:months){
                if(month==null||!month.matches("[1-9][0-9]{3}-(0[1-9]|1[0-2])"))throw invalid();
                try{YearMonth.parse(month);}catch(RuntimeException bad){throw invalid();}
            }
            for(var key:routingKeys)if(key==null||!key.matches("[a-f0-9]{64}"))throw invalid();
            if((keyId==null)!=(signature==null)||keyId!=null&&(!keyId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
                    ||signature.isBlank()||signature.length()>256))throw invalid();
        }
        // 避免将业务事实、签名或范围引用完整写入日志。
        @Override public String toString(){return "SalesBusinessEvent["+kind+",受限]";}
    }
    public static String deterministicId(Kind kind,String ref){
        if(kind==null)throw invalid();uuid(ref);
        return UUID.nameUUIDFromBytes((DOMAIN+":"+kind.name()+":"+ref).getBytes(StandardCharsets.US_ASCII)).toString();
    }
    public static Event unsigned(Kind kind,long company,String factRef,Collection<String> months,Collection<String> routes,long at){
        if(months==null||routes==null)throw invalid();
        return new Event(VERSION,deterministicId(kind,factRef),kind,company,factRef,
                months.stream().distinct().sorted().toList(),routes.stream().distinct().sorted().toList(),at,null,null);
    }
    public static String companyRoute(long company){positive(company);return route("COMPANY",company);}
    public static String personalRoute(long company,long actor){positive(company);positive(actor);return route("PERSONAL",company,actor);}
    public static String storeRoute(long company,long storeOrg,long storeBusiness){positive(company);positive(storeOrg);positive(storeBusiness);return route("STORE",company,storeOrg,storeBusiness);}
    /** 仅原公司确切、旧来源无法证明原店覆盖时，通知该公司已合法登记的门店原月范围。 */
    public static String allStoresRoute(long company){positive(company);return route("STORE_COVERAGE_UNKNOWN",company);}
    private static String route(Object... values) {
        var parts=new ArrayList<Object>();parts.add("sales-business-event-route:v1");parts.addAll(Arrays.asList(values));
        return SalesReportFacts.digest(parts);
    }
    /** 语义哈希与签名键分离：原件重发或合规换签不导致新事件。 */
    public static String payloadHash(Event event){
        if(event==null)throw invalid();
        var parts=new ArrayList<Object>(List.of(DOMAIN,event.contractVersion(),event.eventId(),event.kind().name(),event.companyId(),
                event.factRef(),event.recordedAtMs(),event.months().size()));
        parts.addAll(event.months());parts.add(event.routingKeys().size());parts.addAll(event.routingKeys());
        return SalesReportFacts.digest(parts);
    }
    private static byte[] signingPayload(Event event,String keyId){
        return SalesReportFacts.digest(List.of(DOMAIN,payloadHash(event),keyId)).getBytes(StandardCharsets.US_ASCII);
    }
    public static Event sign(Event event,String keyId,PrivateKey key){
        if(event==null||keyId==null||key==null||event.keyId()!=null)throw invalid();
        String signature=ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,ServiceIdentityCrypto.ED25519,
                signingPayload(event,keyId),key));
        return new Event(event.contractVersion(),event.eventId(),event.kind(),event.companyId(),event.factRef(),event.months(),
                event.routingKeys(),event.recordedAtMs(),keyId,signature);
    }
    /** 延迟/重启后的真实消息仍可验签，防重放依靠持久eventId及语义哈希；不将消息当作用户凭证。 */
    public static void verify(Event event,Map<String,PublicKey> listingKeys){
        if(event==null||event.keyId()==null||event.signature()==null||listingKeys==null)throw invalid();
        PublicKey key=listingKeys.get(event.keyId());
        if(key==null||!ServiceIdentityCrypto.verify(DOMAIN,ServiceIdentityCrypto.ED25519,signingPayload(event,event.keyId()),
                ServiceIdentityCrypto.decodeSignature(event.signature()),key))throw invalid();
    }
    private static void positive(long id){if(id<=0)throw invalid();}
    private static void uuid(String value){
        try{if(value==null||!UUID.fromString(value).toString().equals(value))throw invalid();}
        catch(RuntimeException bad){throw invalid();}
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_SALES_BUSINESS_EVENT");}
}
