package com.bkanent.marketing.draft;

import com.bkanent.common.authz.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** 当前直接源管理权。它不是图像读取、分享、编辑或发布许可。 */
public final class MarketingHrDirectSourceManagement {
    private static final String BASE="/marketing/draft-images/derivative-applications/";
    private final JdbcTemplate jdbc;
    private final MarketingHrPrivateImportManager.CompletedEffect completion;
    private final boolean mixed;
    public MarketingHrDirectSourceManagement(JdbcTemplate jdbc,MarketingHrPrivateImportManager.CompletedEffect completion) {
        this(jdbc,completion,false);
    }
    public MarketingHrDirectSourceManagement(JdbcTemplate jdbc,MarketingHrPrivateImportManager.CompletedEffect completion,boolean mixed) {
        this.jdbc=Objects.requireNonNull(jdbc);this.completion=Objects.requireNonNull(completion);this.mixed=mixed;
    }
    record Entry(UUID image,String publication,String hash,long originalAuthor,UUID ref,long version,String target,
                 long company,long store,long manager,long broker,String effect,String kind,long sourceRevision) { }

    Entry management(UUID image,UUID publication,String hash,long author,long actor,String method,String suffix) {
        var e=entry(image,publication,hash,author);
        if(e==null || e.effect()==null) return null;
        if(actor!=author)requireManager(e,actor,method,suffix);
        requireComplete(e); // 未齐全域时不退回旧人继续办理。
        return e;
    }
    private Entry rawEntry(UUID image) {
        var list=jdbc.query("""
            SELECT publication_id,parent_hash,author_user,case_ref,case_version,target_digest,company_id,original_store,
                   manager_user,manager_broker,effect_receipt,source_kind,source_revision
              FROM marketing_hr_direct_source_responsibility WHERE image_uuid=?
            """,(r,n)->new Entry(image,r.getString(1),r.getString(2),r.getLong(3),UUID.fromString(r.getString(4)),
                r.getLong(5),r.getString(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getString(11),
                r.getString(12),r.getLong(13)),image.toString());
        if(list.size()>1)throw conflict();
        return list.isEmpty()?null:list.get(0);
    }

    private Entry entry(UUID image,UUID publication,String hash,long author) {
        var e=rawEntry(image);
        if(e==null)return null;
        if(e.originalAuthor()!=author)throw conflict();
        if(publication!=null) {
            if(!"DERIVATIVE".equals(e.kind())||e.sourceRevision()!=1||!publication.toString().equals(e.publication())
                    ||!e.hash().equals(hash))throw conflict();
        }else {
            // 原生根图可有正常图版历史；认本案冻结的实际版，不以当前作者或同店推定新管理人。
            if(!"ORIGINAL".equals(e.kind())||!image.toString().equals(e.publication())||!hasExactOriginalVersion(e))throw conflict();
        }
        return e;
    }

    record PrivateEdition(long author,long version,String hash) { }

    PrivateEdition exactNativePrivate(UUID image,long actor,String kind,String signedPath) {
        var e=rawEntry(image);
        if(e==null||e.effect()==null||!e.kind().endsWith("_DRAFT"))return null;
        if(e.publication()!=null||!kind.equals(e.kind())||actor!=e.manager())throw denied();
        var signed=AuthzRequestScope.requireCurrent();
        var binding=AuthzRequestScope.requireOriginalIngress().binding();
        var context=signed.context();
        // 仅本人原有私稿入口、原店及冻结图版；不把接手当共享、上游素材许可或发布权限。
        if(signed.snapshot().businessAdmin()||!Long.valueOf(e.company()).equals(context.companyId())
                ||!Long.valueOf(e.store()).equals(context.orgStoreId())||!Long.valueOf(e.broker()).equals(context.businessIdentities().get("BROKER"))
                ||!"gateway".equals(binding.callerService())||!"marketing-content-service".equals(binding.audience())
                ||!"GET".equals(binding.method())||!signedPath.equals(binding.originalPath())
                ||!signedPath.equals(binding.targetPath())||!binding.query().isEmpty())throw denied();
        requireComplete(e);
        var rows=MarketingOwnedMaterialInventory.readExact(jdbc,e.originalAuthor(),image);
        if(rows.size()!=1||!rows.get(0).privateForReceipt()||!kind.equals(rows.get(0).kind()+"_DRAFT")
                ||rows.get(0).head().version()!=e.sourceRevision()||!e.hash().equals(rows.get(0).head().hash()))throw conflict();
        return new PrivateEdition(e.originalAuthor(),e.sourceRevision(),e.hash());
    }

    void preventNativePrivateMutation(UUID image) {
        var e=rawEntry(image);
        if(e==null||!e.kind().endsWith("_DRAFT"))return;
        if(e.effect()!=null)throw denied();
        var closed=jdbc.queryForObject("""
            SELECT COUNT(*) FROM marketing_hr_case_version
             WHERE case_ref=? AND version_no=? AND phase IN ('APPROVED','APPLYING')
            """,Integer.class,e.ref().toString(),e.version());
        if(!Integer.valueOf(0).equals(closed))throw conflict();
    }

    private boolean hasExactOriginalVersion(Entry e) {
        String id=e.image().toString();
        return jdbc.queryForObject("""
            SELECT COUNT(*) FROM (
              SELECT image_uuid,image_revision,image_hash,owner_user_id FROM marketing_draft_image_publication WHERE image_uuid=?
              UNION ALL
              SELECT image_uuid,image_revision,image_hash,owner_user_id FROM marketing_draft_image_publication_history WHERE image_uuid=?
            ) p WHERE image_revision=? AND image_hash=? AND owner_user_id=?
            """,Integer.class,id,id,e.sourceRevision(),e.hash(),e.originalAuthor())==1;
    }
    void requireManager(Entry e,long actor,String method,String suffix) {
        var sealed=AuthzRequestScope.requireCurrent(); var c=sealed.context();
        var b=AuthzRequestScope.requireOriginalIngress().binding();
        if(actor!=e.manager() || sealed.snapshot().businessAdmin() || !Long.valueOf(e.company()).equals(c.companyId())
                || !Long.valueOf(e.store()).equals(c.orgStoreId()) || !Long.valueOf(e.broker()).equals(c.businessIdentities().get("BROKER"))
                || !"gateway".equals(b.callerService()) || !"marketing-content-service".equals(b.audience())
                || !method.equals(b.method()) || !(BASE+suffix).equals(b.originalPath()) || !b.originalPath().equals(b.targetPath())
                || !b.query().isEmpty()) throw denied();
    }
    void fenceNewWrite(UUID source,UUID publication,String hash,long author) {
        var e=entry(source,publication,hash,author);
        if(e==null||e.effect()!=null)return;
        var closed=jdbc.queryForObject("""
            SELECT COUNT(*) FROM marketing_hr_case_version v
             WHERE v.case_ref=? AND v.version_no=? AND (v.phase IN ('APPROVED','APPLYING'))
            """,Integer.class,e.ref().toString(),e.version());
        if(!Integer.valueOf(0).equals(closed))throw conflict();
    }
    void saveDecision(Entry e,String decision,long actor) {
        // 物理授权记录与原 decision 同一事务；原审批人的记录从不改。
        if(jdbc.update("""
            INSERT INTO marketing_hr_direct_source_decision(decision_id,image_uuid,publication_id,effect_receipt,decided_by)
            VALUES(?,?,?,?,?)
            """,decision,e.image().toString(),e.publication(),e.effect(),actor)!=1)throw conflict();
    }
    boolean issued(UUID image,UUID publication,String hash,long author,String decision,long issuer) {
        if(issuer==author)return true;  // 旧发证人不变；新现经办不是原许可签发人。
        var e=entry(image,publication,hash,author);
        if(e==null || e.effect()==null || issuer!=e.manager())return false;
        var facts=jdbc.queryForList("""
            SELECT decision_id FROM marketing_hr_direct_source_decision
             WHERE decision_id=? AND image_uuid=? AND publication_id=? AND effect_receipt=? AND decided_by=?
            """,String.class,decision,image.toString(),e.publication(),e.effect(),issuer);
        if(!facts.equals(List.of(decision)))return false;
        requireComplete(e);
        return true;
    }
    public record WorkHolder(long user,long version,String sourceRef,java.time.Instant established) { }

    /** 两类许可共用同一已生效当事人；本动作只核管理身份，不继承原作者、浏览或渠道执行权。 */
    public WorkHolder workGrantHolder(UUID image,long company,long expectedOriginal,boolean issuing,RootDerivativeGrantService lineage) {
        var auth=AuthzRequestScope.requireCurrent();
        var signed=auth.context();
        var binding=AuthzRequestScope.requireOriginalIngress().binding();
        String prefix="/marketing/draft-images/library/"+image+"/publication-grants/";
        String action=issuing?"requests/[a-f0-9-]{36}":"[a-f0-9-]{36}/revocation";
        if(!"gateway".equals(binding.callerService())||!"marketing-content-service".equals(binding.audience())
                ||!"PUT".equals(binding.method())||!binding.originalPath().equals(binding.targetPath())
                ||!binding.targetPath().matches(java.util.regex.Pattern.quote(prefix)+action)||!binding.query().isEmpty()
                ||!Long.valueOf(company).equals(signed.companyId()))throw denied();
        var derivatives=jdbc.query("""
            SELECT p.publication_id,p.content_hash,d.creator_id,p.published_at
            FROM marketing_hr_image_origin o JOIN marketing_root_derivative_draft d ON d.image_uuid=o.image_uuid
                 AND d.creator_id=o.author_user AND d.content_hash=o.base_hash AND d.request_id=o.producer_ref
            JOIN marketing_root_derivative_publication p ON p.image_uuid=d.image_uuid AND p.content_hash=d.content_hash
            WHERE d.image_uuid=? AND o.company_id=? AND o.kind='DERIVATIVE'
            """,(r,n)->new Published(UUID.fromString(r.getString(1)),r.getString(2),r.getLong(3),r.getTimestamp(4).toInstant()),
            image.toString(),company);
        if(derivatives.size()>1||(expectedOriginal!=0&&!derivatives.isEmpty()))throw conflict();
        var derived=derivatives.isEmpty()?null:derivatives.get(0);
        if(derived==null&&expectedOriginal==0)return null; // 无独立真实来源，不把留档衍生或私图当成可授权作品。
        long author=derived==null?expectedOriginal:derived.author();
        UUID publication=derived==null?null:derived.id();String hash=derived==null?null:derived.hash();
        if(derived!=null) {
            if(lineage==null)throw denied();
            lineage.requireHistoricalPublicationForDistinctWorkGrant(image,publication,hash,author,company);
        }
        var effective=entry(image,publication,hash,author);
        if(effective!=null&&effective.effect()!=null) {
            if(auth.snapshot().businessAdmin()||!Long.valueOf(effective.company()).equals(signed.companyId())
                    ||!Long.valueOf(effective.store()).equals(signed.orgStoreId())
                    ||!Long.valueOf(effective.broker()).equals(signed.businessIdentities().get("BROKER"))
                    ||AuthzRequestScope.actorId()!=effective.manager())throw denied();
            requireComplete(effective);
            return new WorkHolder(effective.manager(),Math.addExact(1,effective.version()),
                    effective.ref()+"/"+effective.version(),activationTime(effective));
        }
        if(issuing)fenceNewWrite(image,publication,hash,author);
        if(derived==null)return null; // 无正式移交时仍须通过 2800 的原图证明。
        // 这里授的只是受证本作品；不授祖先素材、任一草稿选用、渠道帐号或实际发布能力。
        return new WorkHolder(author,1,derived.id().toString(),derived.established());
    }
    private java.time.Instant activationTime(Entry e) {
        var wire=jdbc.queryForList("""
                SELECT a.auth_wire FROM marketing_hr_case_user_action a
                 WHERE a.case_ref=? AND a.version_no=? AND a.action_name='ACTIVATE'
                """,String.class,e.ref().toString(),e.version());
        if(wire.size()!=1||wire.get(0)==null)throw conflict();
        try {
            var fields=wire.get(0).split("\\n",-1);
            if(fields.length!=7||Long.parseLong(fields[6])!=e.broker())throw conflict();
            return java.time.Instant.ofEpochSecond(Long.parseLong(fields[1]));
        } catch (IllegalArgumentException|java.time.DateTimeException malformed){throw conflict();}
    }
    private record Published(UUID id,String hash,long author,java.time.Instant established) { }

    private void requireComplete(Entry e){
        String receipt=mixed?new com.bkanent.marketing.handoff.MarketingHrMixedReceipt(jdbc)
                .directAggregate(e.ref(),e.version(),e.target(),e.image(),e.effect()):e.effect();
        completion.require(e.ref(),e.version(),e.target(),receipt);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
