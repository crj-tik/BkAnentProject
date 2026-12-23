package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.Entry;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅本平台三类真实本人图库。素材证明不代表许可处置、审批、稿件、发布或正式接手。 */
final class MarketingHrNativeLibraryCoverage {
    record Coverage(boolean knownNonemptyNativeLibrary,int observed,int unknown,List<Item> items){ }
    private record Bound(long company,long store,long actor,long broker,String hash,String ingress,String scope,String proof) { }
    private final JdbcTemplate jdbc;
    private final long company;
    private final TransactionTemplate tx;
    MarketingHrNativeLibraryCoverage(JdbcTemplate j,long company){
        jdbc=j;this.company=company;
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(j.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }
    Long verifiedOriginalStore(HrHandoffCustomerOriginRpc.CaseSource exact) {
        if(exact==null||exact.company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw denied();
        try {
            return tx.execute(st->{
                var persisted=MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,exact.caseRef());
                if(!persisted.equals(exact))throw denied();
                // 不读现门店或人员状态；来源凭据必须先有且指向唯一原门店，再与三类实际全图库重核。
                var scopes=jdbc.queryForList("""
                    SELECT original_store AS store_id FROM marketing_hr_image_origin WHERE company_id=? AND author_user=?
                    UNION
                    SELECT original_store_id AS store_id FROM marketing_hr_private_import_origin WHERE company_id=? AND original_author_id=?
                    ORDER BY store_id LIMIT 2
                    """,Long.class,company,exact.outgoing(),company,exact.outgoing());
                if(scopes.size()!=1||scopes.get(0)==null||scopes.get(0)<1)return null;
                var original=scopes.get(0);
                var candidate=new Target(exact,original,1,digest("marketing-native-library-original-store-only"));
                return observeInSnapshot(candidate).knownNonemptyNativeLibrary()?original:null;
            });
        } catch(DataAccessException|TransactionException err) {throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }
    Coverage observe(Target t){
        if(t==null||t.source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw denied();
        try{return Objects.requireNonNull(tx.execute(st->observeInSnapshot(t)));}
        catch(DataAccessException|TransactionException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }
    Coverage observeInSnapshot(Target t){return observeInSnapshot(t,null);}
    Coverage observeInSnapshot(Target t,List<Item> inherited){
        if(t==null||!TransactionSynchronizationManager.isActualTransactionActive()
                ||!Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),java.sql.Connection.TRANSACTION_SERIALIZABLE))
            throw denied();
        var exact=MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,t.source().caseRef());
        if(!exact.equals(t.source()))throw denied();
        long actor=exact.outgoing();
        var rows=MarketingOwnedMaterialInventory.read(jdbc,actor,null,65);
        if(rows.size()>64)return new Coverage(false,64,1,List.of());
        var versionKeys=new HashSet<UUID>();var refs=new HashSet<String>();var result=new TreeMap<String,Item>();int unknown=0;
        for(var item:rows){
            if(!versionKeys.add(item.id()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            refs.add(item.ref());
            var proof=proof(t,item);
            if(proof==null){unknown++;continue;}
            var signed=item(t,item,proof);
            if(result.put(signed.opaqueRef(),signed)!=null)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        // 旧票丢失、原行篡改归属、异常生成版本、既往接手但本轮不能证明的全部留待核。
        if(unknownOutside(refs,actor,"ORIGINAL:", "SELECT s.image_uuid FROM marketing_draft_image_success s JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id WHERE b.owner_user_id=?")
                ||unknownOutside(refs,actor,"DERIVATIVE:","SELECT image_uuid FROM marketing_root_derivative_draft WHERE creator_id=?")
                ||unknownOutside(refs,actor,"EXTERNAL_UPLOAD:","SELECT image_uuid FROM marketing_private_image_import WHERE owner_user_id=?")
                ||unknownOutside(refs,actor,"","SELECT CONCAT(kind,':',image_uuid) FROM marketing_hr_image_origin WHERE author_user=?")
                ||unknownOutside(refs,actor,"EXTERNAL_UPLOAD:","SELECT image_uuid FROM marketing_hr_private_import_origin WHERE original_author_id=?")
                ||inherited==null&&Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM marketing_hr_private_import_manager WHERE manager_user_id=?)",Boolean.class,actor)))unknown++;
        if(inherited!=null)for(var item:inherited)if(result.put(item.opaqueRef(),item)!=null)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        int count=rows.size()+(inherited==null?0:inherited.size());
        if(count>64)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return new Coverage(count>0&&unknown==0,count,unknown,List.copyOf(result.values()));
    }
    record PrivateAuthored(Entry nativeEntry,Item item,String batch) { }
    PrivateAuthored exactPrivateAuthored(Target t,UUID id,String kind,boolean locking){
        return exactPrivateAuthored(t,id,kind,locking,t.source().outgoing(),null);
    }
    Item exactInheritedAsset(Target t,UUID id,long author,String previous){
        var rows=MarketingOwnedMaterialInventory.readExact(jdbc,author,id);
        if(rows.size()!=1)throw denied();var e=rows.get(0);var checked=proof(t,e,author);
        if(checked==null)throw denied();return item(t,e,checked,previous);
    }
    PrivateAuthored exactPrivateAuthored(Target t,UUID id,String kind,boolean locking,long author,String previous){
        var rows=MarketingOwnedMaterialInventory.readExact(jdbc,author,id);
        if(rows.size()!=1||!rows.get(0).kind().equals(kind)||!rows.get(0).privateForReceipt())throw denied();
        var e=rows.get(0);
        if(locking&&!MarketingOwnedMaterialInventory.lockPrivateReceiptCandidates(jdbc,author,e).equals(List.of(e)))throw denied();
        var checked=proof(t,e,author);
        if(checked==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        String batch=null;
        if("ORIGINAL".equals(kind)){
            var nativeBatch=jdbc.queryForList("""
                SELECT b.batch_id FROM marketing_draft_image_success s JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                 WHERE s.image_uuid=? AND b.owner_user_id=? AND s.image_revision=1 AND b.draft_content_id IS NULL
                """,String.class,id.toString(),author);
            if(nativeBatch.size()!=1)throw denied();
            batch=nativeBatch.get(0);
            if(e.head().version()>1&&!Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_draft_image_edit_content WHERE image_uuid=? AND image_revision=?
                """,Integer.class,id.toString(),e.head().version())))throw denied();
        }
        return new PrivateAuthored(e,item(t,e,checked,previous),batch);
    }
    private static Item item(Target t,Entry e,Bound proof){return item(t,e,proof,null);}
    private static Item item(Target t,Entry e,Bound proof,String previous){
        var alias=digest("marketing-hr-asset-item:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+e.ref());
        // 摘要绑定当前头版、历史独立来源和私有边界，不返回实际图、原会话或授权文本。
        String witness="marketing-hr-asset-version:v1\n"+alias+"\n"+e.head().version()+"\n"+e.head().hash()+"\n"
            +Objects.toString(e.published(),"-")+"\n"+e.scope()+"\n"+Objects.toString(e.organization(),"-")+"\n"
            +Objects.toString(e.lineage(),"-")+"\n"+proof.hash()+"\n"+proof.ingress()+"\n"+proof.scope()+"\n"+proof.proof();
        if(previous!=null)witness+="\n"+previous;
        var version=digest(witness);
        return new Item(alias,version);
    }
    private boolean unknownOutside(Set<String> refs,long actor,String prefix,String template){
        var rows=jdbc.queryForList(template+" LIMIT 65",String.class,actor);
        return rows.size()>64||rows.stream().anyMatch(i->!refs.contains(prefix+i));
    }
    private Bound proof(Target t,Entry e){return proof(t,e,t.source().outgoing());}
    private Bound proof(Target t,Entry e,long author){
        String q=switch(e.kind()){
            case "ORIGINAL" -> """
                SELECT o.company_id,o.original_store,o.author_user,o.author_broker,o.base_hash,o.ingress_digest,o.scope_digest,o.source_digest
                FROM marketing_hr_image_origin o JOIN marketing_draft_image_success s ON s.image_uuid=o.image_uuid AND s.image_revision=1 AND s.image_hash=o.base_hash
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id AND b.batch_id=o.producer_ref AND b.owner_user_id=o.author_user
                JOIN marketing_hr_image_batch_origin x ON x.batch_id=b.batch_id AND x.company_id=o.company_id AND x.original_store=o.original_store
                    AND x.author_user=o.author_user AND x.author_broker=o.author_broker
                WHERE o.kind='ORIGINAL' AND o.image_uuid=?
                """;
            case "DERIVATIVE" -> """
                SELECT o.company_id,o.original_store,o.author_user,o.author_broker,o.base_hash,o.ingress_digest,o.scope_digest,o.source_digest
                FROM marketing_hr_image_origin o JOIN marketing_root_derivative_draft d ON d.image_uuid=o.image_uuid
                    AND d.creator_id=o.author_user AND d.request_id=o.producer_ref AND d.content_hash=o.base_hash
                WHERE o.kind='DERIVATIVE' AND o.image_uuid=?
                """;
            case "EXTERNAL_UPLOAD" -> """
                SELECT o.company_id,o.original_store_id,o.original_author_id,o.original_broker_id,o.sanitized_digest,o.ingress_digest,o.signed_scope_digest,o.submitted_digest
                FROM marketing_hr_private_import_origin o JOIN marketing_private_image_import i ON i.image_uuid=o.image_uuid AND i.owner_user_id=o.original_author_id
                    AND i.content_hash=o.sanitized_digest AND i.request_hash=o.submitted_digest
                WHERE o.image_uuid=?
                """;
            default->throw denied();
        };
        var xs=jdbc.query(q,(r,n)->new Bound(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8)),e.id().toString());
        if(xs.size()!=1)return null;
        var b=xs.get(0);
        return b.company()==company&&b.store()==t.originalStore()&&b.actor()==author&&b.broker()>0&&hash(b.hash())&&hash(b.ingress())
                &&hash(b.scope())&&hash(b.proof())?b:null;
    }
    private static boolean hash(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
