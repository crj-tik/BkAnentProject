package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Item;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只补同一真实四域案件中的一个已发布原生根图；缺出处、其它批次或范围漂移仍拒绝。 */
final class MarketingHrNativeRootSource {
    private final JdbcTemplate jdbc;
    MarketingHrNativeRootSource(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    List<MarketingHrDirectSourceEffect.Direct> bounded(Target target) {
        var ids = com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
                SELECT image_uuid FROM marketing_hr_image_origin
                WHERE kind='ORIGINAL' AND author_user=? ORDER BY image_uuid /* HR_PAGE */
                """, String.class, target.source().outgoing());
        var result=new ArrayList<MarketingHrDirectSourceEffect.Direct>();
        var batches=new java.util.TreeSet<String>();
        for(String raw:ids){
            UUID id=UUID.fromString(raw);
            if(!id.toString().equals(raw))throw unknown();
            var source=hasPublication(id)?cut(target,id):privateSource(target,id,false);
            batches.add(source.batch());
            result.add(new MarketingHrDirectSourceEffect.Direct(source,null));
        }
        var landed=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
                SELECT b.batch_id FROM marketing_draft_image_batch b
                WHERE b.owner_user_id=? ORDER BY b.batch_id /* HR_PAGE */
                """,String.class,target.source().outgoing());
        // 无同案已证原件的失败批、未知老批、超限都不能视为完整的空范围。
        if(!landed.equals(new ArrayList<>(batches)))throw unknown();
        return List.copyOf(result);
    }

    boolean hasPublication(UUID id){
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM marketing_draft_image_publication WHERE image_uuid=?)",Boolean.class,id.toString()));
    }
    MarketingHrDirectSourceEffect.Source privateSource(Target target,UUID id,boolean locking){
        return privateSource(target,id,locking,target.source().outgoing(),null);
    }
    MarketingHrDirectSourceEffect.Source privateSource(Target target,UUID id,boolean locking,long author,String previous){
        var proof=new MarketingHrNativeLibraryCoverage(jdbc,target.source().company()).exactPrivateAuthored(target,id,"ORIGINAL",locking,author,previous);
        var head=proof.nativeEntry().head();
        return new MarketingHrDirectSourceEffect.Source(id,null,head.hash(),proof.item(),proof.batch(),head.version());
    }
    MarketingHrDirectSourceEffect.Source cut(Target target,UUID work){return cut(target,work,target.source().outgoing(),List.of());}
    MarketingHrDirectSourceEffect.Source cut(Target target, UUID work,long author,List<MarketingHrSuccessorMember.Head> history) {
        var heads=new MarketingHrSuccessorMember(jdbc);
        var rows = jdbc.query("""
                SELECT b.batch_id,s.item_id,s.image_hash,p.image_revision,p.image_hash,
                       x.ingress_digest,x.scope_digest,o.ingress_digest,o.scope_digest,o.source_digest
                FROM marketing_hr_image_origin o
                JOIN marketing_draft_image_success s ON s.image_uuid=o.image_uuid AND s.image_revision=1 AND s.image_hash=o.base_hash
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id AND b.batch_id=o.producer_ref AND b.owner_user_id=o.author_user
                JOIN marketing_hr_image_batch_origin x ON x.batch_id=b.batch_id AND x.company_id=o.company_id
                     AND x.original_store=o.original_store AND x.author_user=o.author_user AND x.author_broker=o.author_broker
                JOIN marketing_draft_image_publication p ON p.image_uuid=s.image_uuid AND p.owner_user_id=o.author_user
                WHERE o.kind='ORIGINAL' AND o.image_uuid=? AND o.company_id=? AND o.original_store=? AND o.author_user=?
                  AND b.draft_content_id IS NULL AND o.author_broker>0
                  AND NOT EXISTS (SELECT 1 FROM marketing_root_derivative_draft d WHERE d.image_uuid=o.image_uuid)
                  AND NOT EXISTS (SELECT 1 FROM marketing_private_image_import i WHERE i.image_uuid=o.image_uuid)
                """, (r,n) -> new Anchor(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5),
                r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10)),
                work.toString(), target.source().company(), target.originalStore(), author);
        if (rows.size() != 1) throw unknown();
        var anchor = rows.get(0);
        if (anchor.revision()<1 || !anchor.validHashes()
                || !exactEdition(work, anchor.revision(), anchor.currentHash(), anchor.baseHash(), author))
            throw unknown();
        var witness = new StringBuilder();
        attach(witness, List.of(anchor.batch(),anchor.item(),anchor.baseHash(),Long.toString(anchor.revision()),anchor.currentHash(),
                anchor.batchIngress(),anchor.batchScope(),anchor.ingress(),anchor.scope(),anchor.originDigest()));

        // 原用途许可仍是原版、原申请及原签名人。只把可核实的当前状态写进同案版本，不回填旧证。
        var applications = com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
                SELECT a.application_id,a.requester_id,a.source_revision,a.source_hash,a.requested_use,a.prior_decision_id,
                       a.request_id,a.requested_at,d.decision_id,d.decided_by,d.outcome,d.rejection_reason,d.decided_at,
                       g.grant_id,r.revocation_id,r.revoked_by,r.revoked_at,z.company_id,z.requester_id,b.application_id
                FROM marketing_derivative_application a
                LEFT JOIN marketing_derivative_application_origin z ON z.application_id=a.application_id
                LEFT JOIN marketing_derivative_parent_binding b ON b.application_id=a.application_id
                LEFT JOIN marketing_derivative_decision d ON d.application_id=a.application_id
                LEFT JOIN marketing_derivative_root_grant g ON g.decision_id=d.decision_id
                LEFT JOIN marketing_derivative_root_revocation r ON r.grant_id=g.grant_id
                WHERE a.source_uuid=? ORDER BY a.application_id /* HR_PAGE */
                """, (r,n)->read(r,20), work.toString());
        if (applications.size()>64) throw unknown();
        for(var a:applications) {
            if (!Long.toString(target.source().company()).equals(a.get(17)) || !a.get(1).equals(a.get(18))
                    || a.get(19)!=null || (a.get(8)!=null&&!Long.toString(author).equals(a.get(9))
                       &&history.stream().noneMatch(h->heads.decision(h,work.toString(),a.get(8),Long.parseLong(a.get(9)))))
                    || !exactEdition(work,Long.parseLong(a.get(2)),a.get(3),anchor.baseHash(),author)) throw unknown();
            attach(witness,a);
        }
        // 只有 2800 审计过且原人签发的该作品许可可纳入；其它作品、主体与旧证不参与本案。
        var grants = com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
                SELECT g.grant_id,g.grantee_user_id,g.channel,g.grant_version,g.granted_at_ms,g.valid_from_ms,g.expires_at_ms,
                       g.purpose_note,g.revoked_at_ms,q.grant_id,q.grant_source_ref,q.revoked_at_ms,q.revoked_by_user_id,
                       g.approver_user_id,q.grant_authority_version,q.revoke_authority_version,q.revoke_source_ref
                FROM marketing_publication_work_grant g
                LEFT JOIN marketing_publication_work_grant_proof q ON q.grant_id=g.grant_id
                 AND q.company_id=g.company_id AND q.granted_by_user_id=g.approver_user_id
                WHERE g.work_uuid=? AND g.company_id=? ORDER BY g.grant_id /* HR_PAGE */
                """,(r,n)->read(r,17),work.toString(),target.source().company());
        if (grants.size()>64) throw unknown();
        for (var g:grants) {
            String originalRef=anchor.batch().concat("/").concat(anchor.item());
            boolean grantAuthority=Long.toString(author).equals(g.get(13))&&"1".equals(g.get(14))&&originalRef.equals(g.get(10))
                ||history.stream().anyMatch(h->Long.toString(h.holder()).equals(g.get(13))&&Long.toString(heads.authorityVersion(h)).equals(g.get(14))&&heads.proofRef(h).equals(g.get(10)));
            boolean revokeAuthority=g.get(11)==null&&g.get(12)==null&&g.get(15)==null&&g.get(16)==null
                ||Long.toString(author).equals(g.get(12))&&"1".equals(g.get(15))&&originalRef.equals(g.get(16))
                ||history.stream().anyMatch(h->Long.toString(h.holder()).equals(g.get(12))&&Long.toString(heads.authorityVersion(h)).equals(g.get(15))&&heads.proofRef(h).equals(g.get(16)));
            if (!g.get(0).equals(g.get(9))||!grantAuthority||!revokeAuthority||!java.util.Objects.equals(g.get(8),g.get(11)))throw unknown();
            attach(witness,history.isEmpty()?g.subList(0,13):g);
        }
        if(!history.isEmpty())attach(witness,List.of(MarketingHrSuccessorMember.witness(history.get(history.size()-1))));
        var token=HrHandoffCompletionEvidence.digest("marketing-direct-native-root:item:v1\n"+
                HrHandoffCompletionEvidence.caseKey(target.source(),target.originalStore())+"\n"+work);
        return new MarketingHrDirectSourceEffect.Source(work,work.toString(),anchor.currentHash(),
                new Item(token,com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(witness.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))),anchor.batch(),anchor.revision());
    }

    private boolean exactEdition(UUID work,long revision,String digest,String base,long owner) {
        if (revision<1||!hash(digest)) return false;
        if (revision==1&&!digest.equals(base)) return false;
        return Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM (
                  SELECT image_uuid,image_revision,image_hash,owner_user_id FROM marketing_draft_image_publication WHERE image_uuid=?
                  UNION ALL
                  SELECT image_uuid,image_revision,image_hash,owner_user_id FROM marketing_draft_image_publication_history WHERE image_uuid=?
                ) v WHERE image_revision=? AND image_hash=? AND owner_user_id=?
                """,Integer.class,work.toString(),work.toString(),revision,digest,owner))
                && (revision==1 || Integer.valueOf(1).equals(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM marketing_draft_image_edit e JOIN marketing_draft_image_edit_content c
                      ON e.image_uuid=c.image_uuid AND e.image_revision=c.image_revision
                    WHERE e.image_uuid=? AND e.image_revision=? AND e.image_hash=?
                    """,Integer.class,work.toString(),revision,digest)));
    }
    private static List<String> read(java.sql.ResultSet r,int size)throws java.sql.SQLException {
        var row=new ArrayList<String>(size);
        for(int i=1;i<=size;i++)row.add(r.getString(i));
        return row;
    }
    private static void attach(StringBuilder target,List<String> fields) {
        for(String f:fields) if(f==null)target.append("-1:"); else target.append(f.length()).append(':').append(f);
    }
    private record Anchor(String batch,String item,String baseHash,long revision,String currentHash,String batchIngress,
                          String batchScope,String ingress,String scope,String originDigest) {
        boolean validHashes() { return java.util.stream.Stream.of(baseHash,currentHash,batchIngress,batchScope,ingress,scope,originDigest)
            .allMatch(MarketingHrNativeRootSource::hash); }
    }
    private static boolean hash(String x) {return x!=null&&x.matches("[0-9a-f]{64}");}
    private static AuthzException unknown() {return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
