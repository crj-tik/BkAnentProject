package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.HrHandoffJdbcPages;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 完整的本库盘点索引：只存历史盘点事实，不产生授权、准备票、占位或客户业务写。 */
final class CustomerHrSnapshotArchive {
    private final JdbcTemplate jdbc;
    private final Pin sourcePin;
    private final Clock clock;
    private final TransactionTemplate tx;

    CustomerHrSnapshotArchive(JdbcTemplate jdbc,Pin sourcePin,Clock clock){
        this.jdbc=Objects.requireNonNull(jdbc);this.sourcePin=Objects.requireNonNull(sourcePin);
        this.clock=Objects.requireNonNull(clock);
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }

    record Page(Family family,String coverage,int from,int total,long observed,List<HrHandoffCustomerOriginReader.SnapshotMember> members){
        Page { members=List.copyOf(members); }
    }
    private record Header(String ref,long version,String target,String caseKey,String root,String status,long observed,long expires,String keyId,String signature){}
    private record Range(Family family,String coverage,int expected,int written){}

    UUID store(Target exact,HrHandoffCustomerOriginReader.SnapshotCapture captured,Runnable requireCurrent){
        if(exact==null||captured==null||requireCurrent==null||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var original=captured.source();var nonce=original.nonce();
        // 原签发时限不延长；完整实际盘点从当前本域真签验证后才可存成历史索引。
        original.verify(Domain.CUSTOMER,caseKey(exact.source(),exact.originalStore()),nonce,sourcePin,clock.instant());
        step(requireCurrent,()->{
            one("""
                INSERT INTO customer_hr_snapshot_capture(capture_id,case_ref,version_no,target_digest,case_key,source_digest,
                 source_issued,source_expires,source_key_id,source_signature,status) VALUES(?,?,?,?,?,?,?,?,?,?,'BUILDING')
                """,nonce.toString(),exact.source().caseRef().toString(),exact.version(),exact.binding(),original.caseKey(),original.stableDigest(),
                    original.issued(),original.expires(),original.keyId(),original.signature());
            for(var f:original.cuts()){
                one("INSERT INTO customer_hr_snapshot_family(capture_id,family_name,coverage_revision,expected_count,written_count) VALUES(?,?,?,?,0)",
                    nonce.toString(),f.family().name(),f.coverageRevision(),f.items().size());
            }
        });
        int position=0;
        for(var cut:original.cuts()){
            int total=cut.items().size();
            for(int from=0;from<total;){
                int amount=Math.min(HrHandoffJdbcPages.PAGE_SIZE,total-from);
                var members=captured.members().subList(position,position+amount);
                final int offset=from;
                step(requireCurrent,()->{
                    requireHeader(exact,nonce,original.stableDigest(),"BUILDING");
                    var range=range(nonce,cut.family());
                    if(range.expected()!=total||range.written()!=offset||!range.coverage().equals(cut.coverageRevision()))throw conflict();
                    var values=new ArrayList<Object[]>();
                    for(int i=0;i<members.size();i++){
                        var m=members.get(i);var local=m.row();
                        if(m.family()!=cut.family()||!m.item().equals(cut.items().get(offset+i)))throw conflict();
                        values.add(new Object[]{nonce.toString(),m.family().name(),offset+i,m.item().opaqueRef(),m.item().versionDigest(),
                                local.kind().name(),local.id(),local.profile(),local.oldBroker(),local.profileIdentityRevision()});
                    }
                    int[] results=jdbc.batchUpdate("""
                        INSERT INTO customer_hr_snapshot_member(capture_id,family_name,ordinal_no,opaque_ref,version_digest,
                        resource_kind,resource_id,profile_id,original_broker,profile_identity_revision) VALUES(?,?,?,?,?,?,?,?,?,?)
                        """,values);
                    if(results.length!=amount||java.util.Arrays.stream(results).anyMatch(n->n!=1))throw conflict();
                    if(!members.equals(members(nonce,cut.family(),offset,amount)))throw conflict();
                    one("""
                        UPDATE customer_hr_snapshot_family SET written_count=? WHERE capture_id=? AND family_name=? AND written_count=?
                        """,offset+amount,nonce.toString(),cut.family().name(),offset);
                });
                from=Math.addExact(from,amount);position=Math.addExact(position,amount);
            }
        }
        if(position!=captured.members().size())throw conflict();
        step(requireCurrent,()->{
            requireHeader(exact,nonce,original.stableDigest(),"BUILDING");
            for(var cut:original.cuts()){
                var range=range(nonce,cut.family());
                if(range.expected()!=cut.items().size()||range.written()!=range.expected()
                        ||!range.coverage().equals(cut.coverageRevision()))throw conflict();
            }
            one("UPDATE customer_hr_snapshot_capture SET status='SEALED' WHERE capture_id=? AND status='BUILDING'",nonce.toString());
        });
        return nonce;
    }
    Page page(Target exact,UUID capture,String root,Family family,int from,Runnable requireCurrent){
        if(exact==null||capture==null||family==null||family.domain()!=Domain.CUSTOMER||from<0
                ||from%HrHandoffJdbcPages.PAGE_SIZE!=0||requireCurrent==null||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        if(root==null||!root.matches("[0-9a-f]{64}"))throw conflict();requireCurrent.run();
        return Objects.requireNonNull(tx.execute(status->{
            var header=requireHeader(exact,capture,root,"SEALED");
            var range=range(capture,family);
            if(range.expected()!=range.written()||from>range.expected()||(range.expected()>0&&from==range.expected()))throw conflict();
            int size=Math.min(HrHandoffJdbcPages.PAGE_SIZE,range.expected()-from);
            var rows=members(capture,family,from,size);
            if(rows.size()!=size)throw conflict();
            requireCurrent.run();
            return new Page(family,range.coverage(),from,range.expected(),header.observed(),rows);
        }));
    }
    // 签的只是已封原盘点的本域页回读，observed保留原采集时刻，新签发时刻不代表再次盘点。
    com.bkanent.common.authz.HrHandoffManifestPage provePage(Target exact,UUID capture,String root,Family family,int from,
            Runnable requireCurrent,java.security.PrivateKey actualSourceSigner){
        if(actualSourceSigner==null)throw conflict();
        var page=page(exact,capture,root,family,from,requireCurrent);
        requireCurrent.run();
        var proof=com.bkanent.common.authz.HrHandoffManifestPage.sign(exact,capture,family,root,page.coverage(),from,page.total(),
                page.members().stream().map(HrHandoffCustomerOriginReader.SnapshotMember::item).toList(),List.of(),page.observed(),
                clock.instant(),sourcePin.id(),actualSourceSigner);
        proof.verify(exact,sourcePin,clock.instant());return proof;
    }
    private void step(Runnable requireCurrent,Runnable work){
        requireCurrent.run();
        tx.executeWithoutResult(status->{work.run();requireCurrent.run();});
    }
    private Header requireHeader(Target target,UUID nonce,String root,String state){
        var rows=jdbc.query("""
              SELECT case_ref,version_no,target_digest,case_key,source_digest,status,source_issued,source_expires,source_key_id,source_signature
              FROM customer_hr_snapshot_capture WHERE capture_id=? FOR UPDATE
              """,(r,n)->new Header(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),
                    r.getLong(7),r.getLong(8),r.getString(9),r.getString(10)),nonce.toString());
        if(rows.size()!=1)throw conflict();
        var actual=rows.get(0);
        if(!target.source().caseRef().toString().equals(actual.ref())||target.version()!=actual.version()||!target.binding().equals(actual.target())
                ||!caseKey(target.source(),target.originalStore()).equals(actual.caseKey())||!root.equals(actual.root())||!state.equals(actual.status())
                ||actual.observed()<=0||actual.observed()>clock.instant().getEpochSecond()||actual.expires()<=actual.observed()
                ||actual.expires()-actual.observed()>8||!sourcePin.id().equals(actual.keyId())||actual.signature()==null)throw conflict();
        // 原历史签名只证明原采集根及时间，不被当作后续活授权。
        var original=(actual.root()+"\n"+nonce+"\n"+actual.observed()+"\n"+actual.expires()+"\n"+actual.keyId())
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try{
            if(!com.bkanent.common.security.ServiceIdentityCrypto.verify("bkanent:hr-handoff:completion:v1:source:customer",
                    com.bkanent.common.authz.AuthzContract.ALGORITHM,original,
                    com.bkanent.common.security.ServiceIdentityCrypto.decodeSignature(actual.signature()),sourcePin.key()))throw conflict();
        }catch(IllegalArgumentException bad){throw conflict();}
        return actual;
    }
    private Range range(UUID nonce,Family family){
        var rows=jdbc.query("""
               SELECT coverage_revision,expected_count,written_count FROM customer_hr_snapshot_family
               WHERE capture_id=? AND family_name=? FOR UPDATE
               """,(r,n)->new Range(family,r.getString(1),r.getInt(2),r.getInt(3)),nonce.toString(),family.name());
        if(rows.size()!=1)throw conflict();
        return rows.get(0);
    }
    private List<HrHandoffCustomerOriginReader.SnapshotMember> members(UUID nonce,Family family,int from,int size){
        var rows=jdbc.query("""
               SELECT ordinal_no,opaque_ref,version_digest,resource_kind,resource_id,profile_id,original_broker,profile_identity_revision
               FROM customer_hr_snapshot_member WHERE capture_id=? AND family_name=? AND ordinal_no>=? AND ordinal_no<?
               ORDER BY ordinal_no
               """,(r,n)->{
                    if(r.getInt(1)!=from+n)throw conflict();
                    var item=new Item(r.getString(2),r.getString(3));
                    return new HrHandoffCustomerOriginReader.SnapshotMember(family,item,new CustomerHrResponsibilityCas.LocalItem(
                        CustomerHrResponsibilityCas.Kind.valueOf(r.getString(4)),r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),item.versionDigest()));
               },nonce.toString(),family.name(),from,Math.addExact(from,size));
        if(rows.size()!=size)throw conflict();
        return List.copyOf(rows);
    }
    private void one(String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
