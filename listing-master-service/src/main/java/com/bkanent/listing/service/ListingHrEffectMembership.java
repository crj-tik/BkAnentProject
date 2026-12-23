package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import java.sql.Connection;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 绑定本案实际单项效果与域聚合回执；不证明整域覆盖或授权。 */
final class ListingHrEffectMembership {
    enum Kind {
        SIGNING_WAITLIST("listing_hr_waitlist_handler","waitlist_id"),
        REGISTERED_PROPERTY("listing_hr_registered_property_handler","property_ref"),
        TRADE_COMPLETION_EVIDENCE("listing_hr_completed_trade_receipt","local_ref"),
        APPOINTMENT("listing_hr_appointment_handler","appointment_id"),
        TEMP_APPOINTMENT("listing_hr_temporary_appointment_handler","appointment_id"),
        RETURNED_TRANSFER("listing_hr_transfer_handler","signing_id"),
        PENDING_SIGNING("listing_hr_signing_followup","signing_id"),
        COLLABORATION_BUYER("listing_hr_collaboration_buyer_handler","collaboration_id"),
        RETURNED_SIGNING("listing_hr_returned_signing_handler","signing_id"),
        UNSIGNED_SIGNING("listing_hr_unsigned_signing_handler","draft_id");
        final String table,id;
        Kind(String table,String id){this.table=table;this.id=id;}
    }
    record Member(Kind kind,long listing,UUID item,String effect) {
        Member {if(kind==null||listing<=0||item==null||!hash(effect))throw conflict();}
        String row(){return kind.name()+":"+listing+":"+item+":"+effect;}
    }
    private final JdbcTemplate jdbc;
    ListingHrEffectMembership(JdbcTemplate jdbc){this.jdbc=jdbc;}
    // 仅由已核全域范围和执行权的本地事务调用；物理效果必须在同一事务。
    String record(Target t,String source,List<Member> items) {
        writable();
        if(t==null||!hash(source)||items==null||items.isEmpty()||items.size()>192||items.stream().anyMatch(Objects::isNull))throw conflict();
        var sorted=items.stream().sorted(Comparator.comparing(Member::row)).toList();
        if(sorted.stream().map(m->m.kind()+":"+m.item()).distinct().count()!=sorted.size())throw conflict();
        var c=t.source().caseRef().toString();
        var keys=sorted.stream().map(Member::row).toList();
        var aggregate=HrHandoffCompletionEvidence.digest("listing-hr-domain-effect:v1\n"+t.binding()+"\n"+source+"\n"+String.join("\n",keys));
        for(var m:sorted){
            if(!physical(t,m,false))throw conflict();
        }
        var previous=jdbc.queryForList("SELECT domain_effect FROM listing_hr_domain_effect WHERE case_ref=? AND version_no=? FOR UPDATE",String.class,c,t.version());
        if(!previous.isEmpty()){
            if(!previous.equals(List.of(aggregate))||!new HashSet<>(jdbc.queryForList("SELECT member_key FROM listing_hr_domain_effect_item WHERE domain_effect=?",String.class,aggregate))
                    .equals(new HashSet<>(keys)))throw conflict();
            return aggregate;
        }
        if(jdbc.update("INSERT INTO listing_hr_domain_effect(case_ref,version_no,target_digest,domain_effect) VALUES(?,?,?,?)",c,t.version(),t.binding(),aggregate)!=1)throw conflict();
        for(var k:keys)if(jdbc.update("INSERT INTO listing_hr_domain_effect_item(domain_effect,member_key) VALUES(?,?)",aggregate,k)!=1)throw conflict();
        return aggregate;
    }
    // 与各资源 PREPARED 在同一事务写整域凭据。这里只验证实际成员，不证明清单范围。
    String recordPrepared(Target t,String source,String approval,List<Member> items){
        writable();
        if(t==null||!hash(source)||!hash(approval)||items==null||items.isEmpty()||items.size()>192||items.stream().anyMatch(Objects::isNull))
            throw conflict();
        var ms=items.stream().sorted(Comparator.comparing(Member::row)).toList();
        if(ms.stream().map(m->m.kind()+":"+m.item()).distinct().count()!=ms.size())throw conflict();
        var keys=ms.stream().map(Member::row).toList();
        String ref=t.source().caseRef().toString();
        String receipt=HrHandoffCompletionEvidence.digest("listing-hr-domain-prepare:v1\n"+t.binding()+"\n"+source+"\n"+approval+"\n"+String.join("\n",keys));
        for(var m:ms){
            if(!physical(t,m,true))throw conflict();
        }
        var old=jdbc.queryForList("""
             SELECT domain_prepared FROM listing_hr_domain_prepare WHERE case_ref=? AND version_no=? AND target_digest=? FOR UPDATE
             """,String.class,ref,t.version(),t.binding());
        if(!old.isEmpty()){
            if(!old.equals(List.of(receipt))||!new HashSet<>(jdbc.queryForList("""
                SELECT member_key FROM listing_hr_domain_prepare_item WHERE domain_prepared=?
                """,String.class,receipt)).equals(new HashSet<>(keys)))throw conflict();
            return receipt;
        }
        if(jdbc.update("""
             INSERT INTO listing_hr_domain_prepare(case_ref,version_no,target_digest,domain_prepared)
             VALUES(?,?,?,?)
             """,ref,t.version(),t.binding(),receipt)!=1)throw conflict();
        for(var key:keys)if(jdbc.update("""
             INSERT INTO listing_hr_domain_prepare_item(domain_prepared,member_key) VALUES(?,?)
             """,receipt,key)!=1)throw conflict();
        return receipt;
    }
    private boolean physical(Target t,Member m,boolean preparing){
        String col=preparing?"prepared_id":"effect_id";
        var args=new Object[]{m.item().toString(),m.listing(),t.source().caseRef().toString(),t.version(),t.binding()};
        var direct=jdbc.queryForList("SELECT "+col+" FROM "+m.kind().table+" WHERE "+m.kind().id+
                "=? AND listing_id=? AND case_ref=? AND version_no=? AND target_digest=? FOR UPDATE",String.class,args);
        if(direct.equals(List.of(m.effect())))return true;
        if(!direct.isEmpty())return false;
        // 只有受管后续链的确切新成员才能组成新域回执。
        if(m.kind()!=Kind.REGISTERED_PROPERTY&&m.kind()!=Kind.PENDING_SIGNING&&m.kind()!=Kind.APPOINTMENT
                &&m.kind()!=Kind.RETURNED_TRANSFER&&m.kind()!=Kind.TRADE_COMPLETION_EVIDENCE)return false;
        return jdbc.queryForList("SELECT "+col+" FROM listing_hr_successor_handler WHERE member_id=? AND listing_id=? AND case_ref=? AND version_no=? AND target_digest=? AND member_kind=? FOR UPDATE",
                String.class,args[0],args[1],args[2],args[3],args[4],m.kind().name()).equals(List.of(m.effect()));
    }
    String requirePrepared(UUID c,long v,String target,Member m){
        var rows=jdbc.queryForList("""
            SELECT h.domain_prepared FROM listing_hr_domain_prepare h JOIN listing_hr_domain_prepare_item i ON i.domain_prepared=h.domain_prepared
            WHERE h.case_ref=? AND h.version_no=? AND h.target_digest=? AND i.member_key=?
            """,String.class,c.toString(),v,target,m.row());
        if(rows.size()!=1||!hash(rows.get(0)))throw conflict();return rows.get(0);
    }
    String require(UUID c,long v,String target,Member m){
        var rows=jdbc.queryForList("""
            SELECT h.domain_effect FROM listing_hr_domain_effect h JOIN listing_hr_domain_effect_item i ON i.domain_effect=h.domain_effect
            WHERE h.case_ref=? AND h.version_no=? AND h.target_digest=? AND i.member_key=?
            """,String.class,c.toString(),v,target,m.row());
        if(rows.size()!=1||!hash(rows.get(0)))throw conflict();return rows.get(0);
    }
    static void writable(){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!Integer.valueOf(Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw conflict();
    }
    static boolean hash(String v){return v!=null&&v.matches("[0-9a-f]{64}");}
    static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
