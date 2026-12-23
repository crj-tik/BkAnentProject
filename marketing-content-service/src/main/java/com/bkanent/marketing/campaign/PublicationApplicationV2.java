package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.marketing.draft.DerivativeMarketingAssets;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static com.bkanent.marketing.campaign.PublicationApplicationAuthorization.*;
import static com.bkanent.marketing.campaign.PublicationWorkGrantLedger.CHANNEL;

/** 申请时的目标与材料事实。此处不创建计划、不加载外部账号或投递器。 */
@Component
@ConditionalOnProperty(name="marketing.publication.application-v2.enabled",havingValue="true")
public class PublicationApplicationV2 {
    static final String WRITE="marketing.draft.write.own";
    static final String DEPT="marketing.campaign.publish";
    static final String BODY="/marketing/draft-images/drafts";
    static final String TARGET="/marketing/publication/channels";
    private final JdbcTemplate jdbc;
    private final PublicationApplicationLedger ledger;
    private final PublicationWorkGrantLedger workGrants;
    private final Clock clock=Clock.systemUTC();
    @org.springframework.beans.factory.annotation.Value("${marketing.publication.application-v2-site.enabled:false}")
    private boolean siteOriginEnabled;
    private boolean handoffOriginEnabled;
    @org.springframework.beans.factory.annotation.Autowired
    void configureHandoffOrigin(org.springframework.core.env.Environment env){
        if(!env.getProperty(PublicationFollowUpEvidence.SWITCH,Boolean.class,false))return;
        if(!env.acceptsProfiles(org.springframework.core.env.Profiles.of(com.bkanent.common.authz.HrHandoffIngress.PROFILE)))
            throw new IllegalStateException("新版营销交接原店采证仅允许正式隔离入口");
        com.bkanent.common.authz.HandoffIsolatedAdminSupport.requireLoopback(env);
        handoffOriginEnabled=true;
    }
    private DerivativeMarketingAssets derivative;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useDerivativeAssets(DerivativeMarketingAssets assets) { derivative=assets; }

    public PublicationApplicationV2(JdbcTemplate jdbc) {
        this.jdbc=jdbc;
        this.ledger=new PublicationApplicationLedger(Objects.requireNonNull(jdbc.getDataSource()),clock);
        this.workGrants=new PublicationWorkGrantLedger(jdbc);
    }

    record Target(long department,long version,long grant,long confirmedBy,long epoch) { }
    record Principal(long company,long actor,Long department,long epoch) { }
    record BodyLink(UUID work,UUID grant,long author,String hash,String kind) { }
    record Media(long author,long revision,String hash,Long listing,int trustedIndependent) { }
    record Work(String id,long author,String hash) { }
    record Prior(UUID id,String work,long recipient,String channel,Long expiry,String note) { }

    /** 开启新合同前必须存在本版受管迁移，不因客户端或角色声明绕过安装。 */
    public void requireContract2Migration() {
        if (!Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM bk_schema_migration WHERE migration_id=? AND file_sha256=? AND check_sha256=?
                """,Integer.class,"marketing-publication-contract-2-20261223-v1","31ca8d62638f0cd94ff68e2a0d84289559e8b1ffbc3d55ecff005f0b56939af3","c0e3a1c51d0adbc01d14353e5b93ca7a0b08bbba67e9baa2e8f5a891ff7cbc4f")))
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    public JsonNode apply(long company,long owner,String request,String contractVersion,String channel,String target,JsonNode approved,
            JsonNode source,boolean sourceAllowed,Supplier<JsonNode> returnToWorking) {
        if(company<=0||owner<=0||!CHANNEL.equals(channel))throw denied();
        String targetId=uuid(target).toString();
        var actualTarget=appTarget(company,targetId);
        var scope=new Scope(company,owner,channel,targetId);
        var draft=ref(approved.path("ref"));
        var input=new Input(request,draft,channel,targetId);
        var currentBody=hash(approved.path("body").asText());
        var body=link(company,owner,draft);
        long sourceVersion=positiveVersion(source.path("listingVersion").asText());
        String listing=source.path("listingId").asText();
        boolean live=sourceAllowed&&listing.matches("[1-9][0-9]{0,18}")&&sourceVersion>0
                &&source.path("contentHash").asText().matches("[a-f0-9]{64}");
        var sourceEvidence=live?new BusinessSource(listing,source.path("listingVersion").asText(),source.path("contentHash").asText()):null;
        var missing=new ArrayList<UUID>();
        var materials=new ArrayList<Material>();
        var supplied=new HashMap<UUID,UUID>();
        boolean bodyProven=body!=null&&body.work()!=null&&body.author()>0
                &&currentBody.equals(body.hash())&&("LICENSED".equals(body.kind())
                ? body.author()!=owner&&body.grant()!=null
                : body.author()==owner&&body.grant()==null
                    &&("OWN_WRITTEN".equals(body.kind())||"AGENT_GENERATED".equals(body.kind())));
        UUID own=bodyProven?body.work():uuid(draft.contentId().substring(4));
        if(!bodyProven||!live)missing.add(own);
        materials.add(new Material(Slot.BODY,own,bodyProven?1:draft.revision(),currentBody,bodyProven?body.author():owner,
                new Origin(OriginKind.INDEPENDENT_CREATION,null,null)));
        if(bodyProven&&body.grant()!=null)supplied.put(own,body.grant());
        var assets=approved.path("assetRefs");
        if(!assets.isArray()||assets.size()>9)throw conflict();
        for(var image:assets){
            var id=uuid(image.path("assetId").textValue());
            String digest=image.path("contentHash").asText();
            long version=image.path("version").longValue();
            if(!image.path("version").isIntegralNumber()||!image.path("version").canConvertToLong()||version<=0
                    ||!digest.matches("[a-f0-9]{64}"))throw conflict();
            var media=media(company,id);
            if(media==null&&derivative!=null){
                var proof=derivative.eligible(id,owner,company);
                if(proof!=null)media=new Media(proof.author(),1,proof.hash(),null,1);
            }
            boolean exact=media!=null&&media.author()>0&&media.revision()==version&&digest.equals(media.hash());
            boolean available=exact&&live&&(media.listing()==null||Long.toString(media.listing()).equals(listing));
            var origin=exact&&media.listing()!=null&&live
                    ?new Origin(OriginKind.BUSINESS_EXTRACT,listing,sourceVersion)
                    :new Origin(OriginKind.INDEPENDENT_CREATION,null,null);
            if(!available||media.author()==owner&&media.trustedIndependent()==0)missing.add(id);
            // 图像确已批准选用且企业资料范围仍有效；对象确切版不由新的作品许可替换。
            // 本人真实创作的图权与房源权限分列，不要求本人向本人申请。
            if(available&&media.author()==owner&&media.trustedIndependent()!=0)
                origin=new Origin(OriginKind.INDEPENDENT_CREATION,null,null);
            materials.add(new Material(Slot.IMAGE,id,version,digest,exact?media.author():owner,origin));
        }
        var review=new Reviewed(scope,draft,materials,missing,sourceEvidence,
                new TargetEvidence(actualTarget.department(),actualTarget.version(),actualTarget.grant(),actualTarget.confirmedBy()));
        JsonNode[] work={null};
        var result=ledger.acceptVerified(input,review,supplied,contractVersion,()->{
            work[0]=returnToWorking.get();
            return ref(work[0].path("ref"));
        });
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper().registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var payload=mapper.createObjectNode();
        if(result instanceof PublicationApplicationLedger.Accepted accepted){
            var evidence=accepted.evidence();
            var value=payload.put("state","ACCEPTED").putObject("accepted");
            value.put("applicationId",accepted.applicationId().toString()).put("applicationVersion",accepted.applicationVersion())
                .put("applicantUserId",Long.toString(owner)).put("channel",channel).put("targetRef",targetId)
                .put("acceptedAt",evidence.checkedAt().toString());
            value.set("draft",approved.path("ref"));
            value.set("sourceEvidence",mapper.valueToTree(evidence.source()));
            value.set("targetEvidence",mapper.valueToTree(evidence.targetEvidence()));
            var listed=value.putArray("materials");var authorizations=value.putArray("authorizations");
            evidence.authorizations().forEach(auth->{
                var material=auth.material();
                var node=listed.addObject().put("slot",material.slot().name()).put("materialId",material.workUuid().toString())
                    .put("version",material.version()).put("contentHash",material.contentHash())
                    .put("creatorUserId",Long.toString(material.creatorUserId()));
                node.set("origin",mapper.valueToTree(material.origin()));
                var proof=authorizations.addObject().put("materialId",material.workUuid().toString())
                    .put("kind",auth.grant()==null?"OWN_CREATION":"USER_GRANT")
                    .put("checkedAt",evidence.checkedAt().toString());
                if(auth.grant()!=null)proof.set("grant",mapper.valueToTree(auth.grant()));
            });
            value.set("expiryWarnings",mapper.valueToTree(evidence.warnings()));
        } else {
            var denied=(PublicationApplicationLedger.Returned)result;
            var missingIds=payload.put("state","RETURNED_TO_DRAFT").putArray("unauthorizedMaterialIds");
            denied.unauthorizedMaterialIds().forEach(x->missingIds.add(x.toString()));
            if(work[0]==null||!ref(work[0].path("ref")).equals(denied.workingDraft()))throw conflict();
            payload.set("workingDraft",work[0]);
        }
        return payload;
    }

    Target appTarget(long company,String target) {
        var row=jdbc.query("""
            SELECT b.department_id,b.target_version,b.grant_version,b.confirmed_by,b.credential_epoch
            FROM marketing_application_target_binding b JOIN marketing_independent_text_department_target t
              ON t.target_id=b.target_id AND t.company_id=b.company_id AND t.department_id=b.department_id
              AND t.target_version=b.target_version AND t.active=1
            JOIN marketing_independent_text_department_grant g ON g.target_id=t.target_id AND g.actor_user_id=b.confirmed_by
              AND g.target_version=b.target_version AND g.grant_version=b.grant_version AND g.credential_epoch=b.credential_epoch AND g.active=1
            WHERE b.target_id=? AND b.company_id=? FOR UPDATE
            """,(rs,n)->new Target(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4),rs.getLong(5)),target,company);
        return one(row);
    }
    public void recordSiteOrigin(String application,long company,long actor,Long store,Long broker,String task) {
        // 同一份正式签名受理原证不等于已有展示；不要求开启展示或原部门发送器。
        if((!siteOriginEnabled&&!handoffOriginEnabled)||store==null||broker==null||store<1||broker<1)return;
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||!org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw denied();
        var accepted=ledger.readAccepted(uuid(application),company);
        if(accepted.value().evidence().scope().applicantUserId()!=actor)throw denied();
        jdbc.update("""
            INSERT INTO marketing_v2_publication_site_origin(application_id,company_id,author_id,original_store,original_broker,accepted_sha256,application_task_id)
            VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE application_id=application_id
            """,application,company,actor,store,broker,accepted.digest(),task);
        if(!Integer.valueOf(1).equals(jdbc.queryForObject("""
            SELECT COUNT(*) FROM marketing_v2_publication_site_origin WHERE application_id=? AND company_id=? AND author_id=?
                AND original_store=? AND original_broker=? AND accepted_sha256=? AND application_task_id=?
            """,Integer.class,application,company,actor,store,broker,accepted.digest(),task)))throw conflict();
    }

    void confirmTarget(long department,String target) {
        var p=scope(DEPT,"PUT",TARGET+"/"+department+"/v2-application-targets/"+target+"/confirmation");
        if(!Long.valueOf(department).equals(p.department()))throw denied();
        var actual=one(jdbc.query("""
            SELECT t.target_version,g.grant_version FROM marketing_independent_text_department_target t
            JOIN marketing_independent_text_department_grant g ON g.target_id=t.target_id AND g.target_version=t.target_version
            WHERE t.target_id=? AND t.company_id=? AND t.department_id=? AND t.active=1
              AND g.actor_user_id=? AND g.credential_epoch=? AND g.active=1 FOR UPDATE
            """,(r,n)->new Target(department,r.getLong(1),r.getLong(2),p.actor(),p.epoch()),target,p.company(),department,p.actor(),p.epoch()));
        if(!p.equals(scope(DEPT,"PUT",TARGET+"/"+department+"/v2-application-targets/"+target+"/confirmation")))throw denied();
        // 明示站内新用途才可选；纯文目标登记单独存在不自动授权普通稿，也不产生队列或账号权限。
        jdbc.update("""
            INSERT INTO marketing_application_target_binding(target_id,company_id,department_id,target_version,
                grant_version,confirmed_by,credential_epoch)
            VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE target_version=VALUES(target_version),
                grant_version=VALUES(grant_version),confirmed_by=VALUES(confirmed_by),credential_epoch=VALUES(credential_epoch)
            """,target,p.company(),department,actual.version(),actual.grant(),actual.confirmedBy(),actual.epoch());
    }

    private BodyLink link(long company,long owner,Draft draft) {
        return jdbc.query("""
            SELECT l.body_work_id,l.referenced_grant_id,w.author_user_id,w.body_sha256,l.evidence_kind
            FROM marketing_application_body_link l LEFT JOIN marketing_application_body_work w
                 ON w.work_id=l.body_work_id AND w.company_id=l.company_id AND w.body_sha256=l.body_sha256
            WHERE l.draft_id=? AND l.draft_revision<=? AND l.company_id=? AND l.owner_user_id=?
            ORDER BY l.draft_revision DESC LIMIT 1
            """,(r,n)->new BodyLink(r.getString(1)==null?null:uuid(r.getString(1)),r.getString(2)==null?null:uuid(r.getString(2)),
                r.getLong(3),r.getString(4),r.getString(5)),draft.contentId(),draft.revision(),company,owner).stream().findFirst().orElse(null);
    }
    private Media media(long company,UUID id) {
        // 精确当前图版仍由现业务走出版头锁；仅凭图库展示或客户端选图不能当作真实来源。
        return jdbc.query("""
            SELECT p.owner_user_id,p.image_revision,p.image_hash,b.listing_id,
                   CASE WHEN oa.original_user_id=b.owner_user_id OR o.author_user=b.owner_user_id THEN 1 ELSE 0 END
            FROM marketing_draft_image_publication p
            JOIN marketing_draft_image_success s ON s.image_uuid=p.image_uuid AND s.image_revision=1
            JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id AND b.owner_user_id=p.owner_user_id
            LEFT JOIN marketing_publication_original_authority oa ON CAST(oa.work_uuid AS BINARY)=CAST(p.image_uuid AS BINARY) AND oa.company_id=?
                AND CAST(oa.batch_id AS BINARY)=CAST(s.batch_id AS BINARY) AND CAST(oa.item_id AS BINARY)=CAST(s.item_id AS BINARY)
                AND CAST(oa.original_hash AS BINARY)=CAST(s.image_hash AS BINARY)
            LEFT JOIN marketing_hr_image_origin o ON CAST(o.image_uuid AS BINARY)=CAST(p.image_uuid AS BINARY)
                AND CAST(o.producer_ref AS BINARY)=CAST(b.batch_id AS BINARY)
                AND CAST(o.base_hash AS BINARY)=CAST(s.image_hash AS BINARY) AND o.company_id=?
                AND o.kind='ORIGINAL'
            WHERE p.image_uuid=? FOR UPDATE
            """,(r,n)->new Media(r.getLong(1),r.getLong(2),r.getString(3),r.getObject(4,Long.class),r.getInt(5)),
                company,company,id.toString()).stream().findFirst().orElse(null);
    }

    Work ownBody(String draft,long revision,String digest) {
        var p=scope(WRITE,"GET",BODY+"/"+draft+"/application-bodies/"+revision+"/"+digest);
        var content=one(jdbc.query("""
            SELECT v.draft_json FROM marketing_workflow_draft_revision v JOIN marketing_workflow_draft_approval a
              ON a.content_id=v.content_id AND a.revision_no=v.revision_no
            WHERE v.content_id=? AND v.revision_no=? AND v.content_hash=? AND a.owner_user_id=?
            """,(rs,n)->rs.getString(1),draft,revision,digest,p.actor()));
        var linked=link(p.company(),p.actor(),new Draft(draft,revision,digest));
        if(linked==null||linked.work()==null||linked.author()!=p.actor()||"LICENSED".equals(linked.kind()))throw denied();
        try{
            if(!linked.hash().equals(hash(new com.fasterxml.jackson.databind.ObjectMapper().readTree(content).path("body").asText())))throw denied();
        }catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw conflict();}
        return new Work(linked.work().toString(),linked.author(),linked.hash());
    }

    UUID issueBody(String work,String request,long recipient,String channel,Instant expiry,String note) {
        var p=scope(WRITE,"PUT",BODY+"/application-body-grants/"+work+"/requests/"+request);
        if(recipient<=0||recipient==p.actor()||!CHANNEL.equals(channel)||(note!=null&&note.codePointCount(0,note.length())>1000))throw invalid();
        var own=lockBody(work,p);
        if(!p.equals(scope(WRITE,"PUT",BODY+"/application-body-grants/"+work+"/requests/"+request)))throw denied();
        var now=clock.instant().truncatedTo(ChronoUnit.MILLIS);
        if(expiry!=null&&!expiry.equals(expiry.truncatedTo(ChronoUnit.MILLIS)))throw invalid();
        var prior=jdbc.query("""
             SELECT g.grant_id,g.work_uuid,g.grantee_user_id,g.channel,g.expires_at_ms,g.purpose_note
             FROM marketing_publication_work_grant_proof p JOIN marketing_publication_work_grant g ON g.grant_id=p.grant_id
             WHERE p.company_id=? AND p.granted_by_user_id=? AND p.request_uuid=?
             """,(r,n)->new Prior(uuid(r.getString(1)),r.getString(2),r.getLong(3),r.getString(4),r.getObject(5,Long.class),r.getString(6)),
                p.company(),p.actor(),request).stream().findFirst().orElse(null);
        if(prior!=null){
            if(!work.equals(prior.work())||recipient!=prior.recipient()||!channel.equals(prior.channel())
                ||!Objects.equals(expiry==null?null:expiry.toEpochMilli(),prior.expiry())||!Objects.equals(note,prior.note()))throw conflict();
            return prior.id();
        }
        if(expiry!=null&&!expiry.isAfter(now))throw invalid();
        var id=workGrants.recordApproval(new PublicationWorkGrantLedger.Approval(p.company(),p.actor(),recipient,
             uuid(work),channel,now,now,expiry,note));
        jdbc.update("""
            INSERT INTO marketing_publication_work_grant_proof(grant_id,company_id,granted_by_user_id,request_uuid,
                grant_authority_version,grant_source_ref) VALUES(?,?,?,?,1,?)
            """,id.toString(),p.company(),p.actor(),request,"body:"+own.hash());
        return id;
    }

    Instant revokeBody(String work,String grant) {
        var p=scope(WRITE,"PUT",BODY+"/application-body-grants/"+work+"/"+grant+"/revocation");
        var own=lockBody(work,p);
        var row=one(jdbc.query("""
            SELECT g.revoked_at_ms,p.revoked_at_ms FROM marketing_publication_work_grant g
            JOIN marketing_publication_work_grant_proof p ON p.grant_id=g.grant_id AND p.company_id=g.company_id
                AND p.granted_by_user_id=g.approver_user_id
            WHERE g.grant_id=? AND g.work_uuid=? AND g.company_id=? AND g.approver_user_id=? AND p.grant_source_ref=? FOR UPDATE
            """,(r,n)->List.of(r.getLong(1),r.getLong(2)),grant,work,p.company(),p.actor(),"body:"+own.hash()));
        if(!p.equals(scope(WRITE,"PUT",BODY+"/application-body-grants/"+work+"/"+grant+"/revocation")))throw denied();
        if(!row.get(0).equals(row.get(1)))throw conflict();
        if(row.get(0)>0)return Instant.ofEpochMilli(row.get(0));
        var now=clock.instant().truncatedTo(ChronoUnit.MILLIS);
        if(!workGrants.revoke(uuid(grant),p.company(),p.actor(),now)
                ||jdbc.update("""
                    UPDATE marketing_publication_work_grant_proof SET revoked_by_user_id=?,revoked_at_ms=?,
                      revoke_authority_version=1,revoke_source_ref=? WHERE grant_id=? AND revoked_at_ms IS NULL
                    """,p.actor(),now.toEpochMilli(),"body:"+own.hash(),grant)!=1)throw conflict();
        return now;
    }

    private Work lockBody(String work,Principal p) {
        return one(jdbc.query("""
            SELECT work_id,author_user_id,body_sha256 FROM marketing_application_body_work
            WHERE work_id=? AND company_id=? AND author_user_id=? FOR UPDATE
            """,(r,n)->new Work(r.getString(1),r.getLong(2),r.getString(3)),work,p.company(),p.actor()));
    }

    static Principal scope(String op,String method,String path) {
        AuthzRequestScope.requireOperation(op);
        var c=AuthzRequestScope.requireCurrent().context();var b=AuthzRequestScope.requireOriginalIngress().binding();
        if(c.companyId()==null||c.companyId()<=0||!method.equals(b.method())||!path.equals(b.targetPath())
                ||!path.equals(b.originalPath())||!b.query().isEmpty()||!"gateway".equals(b.callerService())
                ||!"marketing-content-service".equals(b.audience()))throw denied();
        return new Principal(c.companyId(),AuthzRequestScope.actorId(),c.departmentId(),c.credentialEpoch());
    }

    static Draft ref(JsonNode node) {
        String id=node.path("contentId").textValue();
        var rev=node.path("revision");
        if(id==null||!id.startsWith("mwd-")||!rev.isIntegralNumber()||!rev.canConvertToLong())throw invalid();
        uuid(id.substring(4));
        return new Draft(id,rev.longValue(),node.path("contentHash").textValue());
    }
    static UUID uuid(String raw) {
        try{var id=UUID.fromString(raw);if(id.toString().equals(raw))return id;}catch(RuntimeException rejected){/* 标准形式不匹配。 */}
        throw invalid();
    }
    private static long positiveVersion(String label){
        try{return label.startsWith("listing-v")?Long.parseLong(label.substring(9)):0;}catch(NumberFormatException invalid){return 0;}
    }
    static <T> T one(List<T> rows){if(rows.size()!=1)throw denied();return rows.get(0);}
    static String hash(String text){return AuthzCanonicalHash.bodyHash(text.getBytes(StandardCharsets.UTF_8));}
    static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
