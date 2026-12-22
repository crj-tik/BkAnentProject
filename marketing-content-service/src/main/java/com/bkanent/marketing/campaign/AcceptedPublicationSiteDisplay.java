package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.ListingAcceptedPublicationCheck;
import com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import static com.bkanent.marketing.campaign.PublicationApplicationV2.*;
import static com.bkanent.marketing.campaign.PublicationApplicationAuthorization.*;

/** 原工作台确切站内投影。展示结果来自本事务，不读取 MQ、旧渠道账号或原会话。 */
@RestController
@ConditionalOnProperty(name=AcceptedPublicationSiteDisplay.SWITCH,havingValue="true")
public final class AcceptedPublicationSiteDisplay {
    static final String SWITCH="marketing.publication.application-v2-site.enabled";
    static final String ROOT=ListingAcceptedPublicationCheck.ROOT;
    private static final String READ=ROOT+"{applicationId}/site-display";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ObjectReader commands;
    private final TransactionTemplate tx;
    private final PublicationApplicationLedger ledger;
    private final PublicationApplicationV2 applications;
    private final AcceptedPublicationListingSource listings;
    private final ReviewedImageArtifacts images;
    private final SiteDisplayGrantContinuity rights;
    private final Clock clock=Clock.systemUTC();
    private String headCursor="",lossCursor="";
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private TradeCaseSiteDisplay completedCases;

    public AcceptedPublicationSiteDisplay(JdbcTemplate jdbc,ObjectMapper json,PlatformTransactionManager manager,
            PublicationApplicationV2 applications,AcceptedPublicationListingSource listings,ReviewedImageArtifacts images){
        this.jdbc=jdbc;this.json=json;this.applications=applications;this.listings=listings;this.images=images;
        this.commands=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.rights=new SiteDisplayGrantContinuity(jdbc);
        this.ledger=new PublicationApplicationLedger(Objects.requireNonNull(jdbc.getDataSource()),clock);
        this.tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    @PutMapping(path=ROOT+"{applicationId}/site-display-confirmations/{commandId}",consumes="application/json")
    public ResponseEntity<ApiResponse<View>> show(@PathVariable("applicationId") String rawApp,@PathVariable("commandId") String rawCommand,
                                                  @RequestBody byte[] body){
        var app=uuid(rawApp);var command=uuid(rawCommand).toString();
        var path=ListingAcceptedPublicationCheck.path(app.toString(),command,2);
        var actor=scope(DEPT,"PUT",path);
        String payload=AuthzCanonicalHash.bodyHash(body);
        if(!payload.equals(AuthzRequestScope.requireOriginalIngress().binding().bodyHash()))throw denied();
        try{
            JsonNode n=commands.readValue(body);
            if(n==null||!n.isObject()||n.size()!=1||!n.path("confirm").isBoolean()||!n.path("confirm").booleanValue())throw invalid();
        }catch(java.io.IOException malformed){throw invalid();}
        return ok(transact(()->{
            if(completedCases!=null&&completedCases.handles(app.toString()))
                return completedCases.show(app.toString(),command,payload,actor,path);
            var accepted=ledger.readAccepted(app,actor.company());
            var p=accepted.value().evidence();
            if(!operator(p,actor))throw denied();
            var exact=get(app.toString());
            if(exact.isPresent()){
                if(!exact.get().command().equals(command)||!exact.get().commandHash().equals(payload))throw conflict();
                return view(accepted,exact.get());
            }
            var origin=origin(accepted).orElseThrow(AcceptedPublicationSiteDisplay::missingOrigin);
            var approval=AcceptedPublicationDraftProof.approved(jdbc,json,images,p);
            listings.verify(app,command,p,actor,2);
            if(!actor.equals(scope(DEPT,"PUT",path))||!operator(p,actor))throw denied();
            String key=hash(actor.company()+":"+p.scope().applicantUserId()+":"+p.input().draft().contentId()+":"+p.scope().targetRef()+":"+p.scope().channel());
            var previous=head(key);
            var raced=get(app.toString());
            if(raced.isPresent()){
                if(!raced.get().command().equals(command)||!raced.get().commandHash().equals(payload))throw conflict();
                return view(accepted,raced.get());
            }
            // 恢复只能是旧显示之后重新受理的原人新申请；历史已受理另一键不能被换成复活命令。
            if(previous.isPresent()&&p.checkedAt().toEpochMilli()<=previous.get().shown())throw conflict();
            long now=clock.millis();
            for(var a:p.authorizations())if(rights.firstGap(p,a,now).isPresent())throw conflict();
            if(previous.isPresent())requireFreshConfirmation(previous.get(),p,approval);
            var row=new Display(UUID.randomUUID().toString(),app.toString(),key,command,payload,approval.id(),actor.actor(),now);
            jdbc.update("""
                INSERT INTO marketing_v2_publication_site_display(display_id,application_id,logical_key,command_id,command_hash,
                     approval_id,publisher_id,shown_at_ms) VALUES(?,?,?,?,?,?,?,?)
                """,row.id(),row.app(),row.key(),row.command(),row.commandHash(),row.approval(),row.publisher(),row.shown());
            if(origin.author()!=p.scope().applicantUserId())throw conflict();
            int pos=0;
            for(var a:p.authorizations()){
                var m=a.material();String rendered=pos==0?null:approval.images().get(pos-1);
                jdbc.update("""
                    INSERT INTO marketing_v2_publication_site_material(display_id,position_no,work_uuid,work_version,
                        source_sha256,rendered_sha256,original_grant_id) VALUES(?,?,?,?,?,?,?)
                    """,row.id(),pos++,m.workUuid().toString(),m.version(),m.contentHash(),rendered,
                        a.grant()==null?null:a.grant().grantId().toString());
            }
            if(previous.isPresent()){
                if(jdbc.update("UPDATE marketing_v2_publication_site_head SET display_id=? WHERE logical_key=? AND display_id=?",
                        row.id(),key,previous.get().id())!=1)throw conflict();
            }else{
                jdbc.update("INSERT INTO marketing_v2_publication_site_head(logical_key,display_id) VALUES(?,?)",key,row.id());
            }
            return view(accepted,row);
        }));
    }

    @GetMapping(READ)
    public ResponseEntity<ApiResponse<View>> read(@PathVariable("applicationId") String rawApp) {
        var id=uuid(rawApp).toString();
        return ok(transact(()->{
            var path=ROOT+id+"/site-display";
            if(completedCases!=null&&completedCases.handles(id))return completedCases.read(id,path);
            var read=allowed(id,path);
            var prior=get(id);
            if(prior.isEmpty())return new View(id,null,"NOT_DISPLAYED",read.canConfirm()&&origin(read.accepted()).isPresent(),null,null,List.of());
            var result=view(read.accepted(),prior.get());
            allowed(id,path);
            return result;
        }));
    }

    @GetMapping(READ+"/{displayId}/images/{assetId}")
    public ResponseEntity<byte[]> pixels(@PathVariable("applicationId") String app,@PathVariable("displayId") String display,
                                           @PathVariable("assetId") String image) {
        uuid(app);uuid(display);uuid(image);
        var path=ROOT+app+"/site-display/"+display+"/images/"+image;
        var result=transact(()->{
            if(completedCases!=null&&completedCases.handles(app))return completedCases.pixels(app,display,image,path);
            var read=allowed(app,path);
            var d=get(app);
            if(d.isEmpty()||!d.get().id().equals(display))return Optional.<byte[]>empty();
            var shown=view(read.accepted(),d.get());
            var exact=shown.images().stream().filter(x->x.assetId().equals(image)).findFirst();
            if(exact.isEmpty())return Optional.<byte[]>empty();
            var p=read.accepted().value().evidence().input().draft();
            var i=exact.get();
            byte[] bytes=images.read(p.contentId(),p.revision(),new ImageRef(uuid(image),i.version(),i.contentHash()));
            allowed(app,path);
            // 像素读取期间再次核权限；没有可用原件或已失权，不能回退到源图/审核预览。
            if(bytes==null||!AuthzCanonicalHash.bodyHash(bytes).equals(i.displayHash())
                    ||view(read.accepted(),d.get()).images().stream().noneMatch(i::equals))return Optional.<byte[]>empty();
            return Optional.of(bytes);
        });
        return result.map(b->ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noStore()).body(b))
                .orElseGet(()->ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }

    private Read allowed(String app,String path) {
        var c=AuthzRequestScope.requireCurrent().context();
        if(c.companyId()==null||c.companyId()<1)throw denied();
        var accepted=ledger.readAccepted(uuid(app),c.companyId());
        var p=accepted.value().evidence();
        if(p.scope().applicantUserId()==AuthzRequestScope.actorId()){
            scope(WRITE,"GET",path);
            return new Read(accepted,false);
        }
        var actor=scope(DEPT,"GET",path);
        if(!operator(p,actor))throw denied();
        return new Read(accepted,true);
    }

    private boolean operator(ReadyForAtomicAcceptance p,Principal actor){
        var fixed=p.targetEvidence();
        if(actor.company()!=p.scope().companyId()||actor.actor()==p.scope().applicantUserId()||actor.actor()!=fixed.confirmedBy()
                ||!Objects.equals(actor.department(),fixed.department()))return false;
        var current=applications.appTarget(actor.company(),p.scope().targetRef());
        return current.department()==fixed.department()&&current.version()==fixed.targetVersion()
                &&current.grant()==fixed.grantVersion()&&current.confirmedBy()==fixed.confirmedBy()&&current.epoch()==actor.epoch();
    }

    private void requireFreshConfirmation(Display previous,ReadyForAtomicAcceptance p,
            AcceptedPublicationDraftProof.Approved approval) {
        // 当前头仍在同一行锁内。复用原实际作品时先核准原展示，不能因扫描尚没落失权行而绕开新确认。
        var old=ledger.readAccepted(uuid(previous.app()),p.scope().companyId());
        var oldProof=old.value().evidence();
        if(!oldProof.scope().equals(p.scope())||!oldProof.input().draft().contentId().equals(p.input().draft().contentId()))
            throw conflict();
        if(oldProof.authorizations().stream().anyMatch(before->p.authorizations().stream()
                .anyMatch(after->before.material().workUuid().equals(after.material().workUuid()))))view(old,previous);
        Instant approvedAt=null;
        for(var a:p.authorizations()) {
            // 用稳定作品 UUID 匹配原实际使用。正文先失权已结束整份展示时，不误纳之后才失权的图片。
            Long lost=jdbc.queryForObject("""
                SELECT MAX(l.loss_ms) FROM marketing_v2_publication_site_display d
                JOIN marketing_v2_publication_site_material m ON m.display_id=d.display_id
                JOIN marketing_v2_publication_site_loss l ON l.display_id=m.display_id AND l.position_no=m.position_no
                LEFT JOIN marketing_v2_publication_site_loss b ON b.display_id=d.display_id AND b.position_no=0
                WHERE d.logical_key=? AND m.work_uuid=? AND l.loss_ms>=d.shown_at_ms
                    AND (m.position_no=0 OR b.loss_ms IS NULL OR b.loss_ms>=l.loss_ms)
                """,Long.class,previous.key(),a.material().workUuid().toString());
            if(lost==null)continue;
            if(approvedAt==null)approvedAt=one(jdbc.query("""
                SELECT approved_at FROM marketing_workflow_draft_approval
                WHERE approval_id=? AND owner_user_id=? AND content_id=? AND revision_no=?
                """,(r,n)->r.getTimestamp(1).toInstant(),approval.id(),p.scope().applicantUserId(),
                p.input().draft().contentId(),p.input().draft().revision()));
            var grant=a.grant();
            if(!freshConfirmation(approvedAt,lost,grant==null?null:grant.validFrom(),p.checkedAt()))throw conflict();
        }
    }

    static boolean freshConfirmation(Instant approved,long previousLoss,Instant authorizedFrom,Instant accepted) {
        return approved.isAfter(Instant.ofEpochMilli(previousLoss))
                &&(authorizedFrom==null||!approved.isBefore(authorizedFrom))
                &&approved.toEpochMilli()<=accepted.toEpochMilli();
    }

    private Optional<Origin> origin(PublicationApplicationLedger.StoredAcceptance a){
        var s=a.value().evidence().scope();
        return jdbc.query("""
            SELECT author_id,original_store FROM marketing_v2_publication_site_origin
            WHERE application_id=? AND company_id=? AND author_id=? AND accepted_sha256=? FOR UPDATE
            """,(r,n)->new Origin(r.getLong(1),r.getLong(2)),a.value().applicationId().toString(),s.companyId(),
                s.applicantUserId(),a.digest()).stream().findFirst();
    }

    private Optional<Display> get(String application){
        return jdbc.query("""
            SELECT display_id,application_id,logical_key,command_id,command_hash,approval_id,publisher_id,shown_at_ms
            FROM marketing_v2_publication_site_display WHERE application_id=?
            """,(r,n)->readDisplay(r),application).stream().findFirst();
    }
    private Optional<Display> head(String key){
        return jdbc.query("""
            SELECT d.display_id,d.application_id,d.logical_key,d.command_id,d.command_hash,d.approval_id,d.publisher_id,d.shown_at_ms
            FROM marketing_v2_publication_site_head h JOIN marketing_v2_publication_site_display d ON h.display_id=d.display_id
            WHERE h.logical_key=? FOR UPDATE
            """,(r,n)->readDisplay(r),key).stream().findFirst();
    }
    private static Display readDisplay(java.sql.ResultSet r)throws java.sql.SQLException{
        return new Display(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getLong(7),r.getLong(8));
    }

    private View view(PublicationApplicationLedger.StoredAcceptance a,Display d){
        var current=head(d.key());
        if(current.isEmpty()||!current.get().id().equals(d.id()))return hidden(d,"SUPERSEDED");
        var p=a.value().evidence();var ref=p.input().draft();
        if(origin(a).isEmpty()||d.publisher()!=p.targetEvidence().confirmedBy())throw conflict();
        var materials=jdbc.query("""
            SELECT position_no,work_uuid,work_version,source_sha256,rendered_sha256,original_grant_id
            FROM marketing_v2_publication_site_material WHERE display_id=? ORDER BY position_no FOR UPDATE
            """,(r,n)->new MaterialRow(r.getInt(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6)),d.id());
        if(materials.size()!=p.authorizations().size()||materials.isEmpty())throw conflict();
        var deniedPositions=observe(d,p,materials);
        if(deniedPositions.contains(0))return hidden(d,"WITHDRAWN");
        String raw=one(jdbc.query("""
            SELECT r.draft_json FROM marketing_workflow_draft_approval v JOIN marketing_workflow_draft_revision r
              ON v.content_id=r.content_id AND v.revision_no=r.revision_no
            WHERE v.approval_id=? AND v.owner_user_id=? AND v.content_id=? AND v.revision_no=? AND r.content_hash=?
            """,(r,n)->r.getString(1),d.approval(),p.scope().applicantUserId(),ref.contentId(),ref.revision(),ref.contentHash()));
        var style=AcceptedPublicationDraftProof.parse(json,raw);String body=style.path("body").textValue();
        if(body==null||!ref.equals(ref(style.path("ref")))||!hash(body).equals(materials.get(0).src()))throw conflict();
        List<Picture> visible=materials.stream().filter(x->x.position()>0&&!deniedPositions.contains(x.position()))
                .map(x->new Picture(x.work(),x.version(),x.src(),x.rendered())).toList();
        return new View(d.app(),d.id(),deniedPositions.isEmpty()?"VISIBLE":"PARTIALLY_WITHDRAWN",false,
                style.path("title").textValue(),body,visible);
    }

    private Set<Integer> observe(Display d,ReadyForAtomicAcceptance p,List<MaterialRow> materials) {
        var excluded=new HashSet<>(jdbc.queryForList("""
            SELECT position_no FROM marketing_v2_publication_site_loss WHERE display_id=? ORDER BY position_no FOR UPDATE
            """,Integer.class,d.id()));
        long at=clock.millis();
        for(int pos=0;pos<materials.size();pos++){
            var a=p.authorizations().get(pos);var m=a.material();var r=materials.get(pos);
            if(r.position()!=pos||!m.workUuid().toString().equals(r.work())||m.version()!=r.version()||!m.contentHash().equals(r.src())
                    ||(pos==0)!=(m.slot()==Slot.BODY)
                    ||!Objects.equals(r.grant(),a.grant()==null?null:a.grant().grantId().toString()))throw conflict();
            if(excluded.contains(pos))continue;
            var gap=rights.firstGap(p,a,at);
            if(gap.isEmpty())continue;
            if(gap.get().at()<d.shown())throw conflict();
            // 读取立即挡掉确切失权内容。即使随后处置写入暂时失败，待办仍真实保留且不作正文/图片回退。
            jdbc.update("""
                INSERT INTO marketing_v2_publication_site_loss(loss_id,display_id,position_no,loss_grant_id,loss_ms,cutoff_ms)
                VALUES(?,?,?,?,?,?)
                """,UUID.randomUUID().toString(),d.id(),pos,gap.get().grant(),gap.get().at(),gap.get().at());
            excluded.add(pos);
        }
        return excluded;
    }

    @Scheduled(fixedDelayString="${marketing.publication.application-v2-site.scan-delay-ms:1000}")
    synchronized void reconcile() {
        var heads=jdbc.query("""
            SELECT h.logical_key,d.application_id,o.company_id FROM marketing_v2_publication_site_head h
            JOIN marketing_v2_publication_site_display d ON h.display_id=d.display_id
            JOIN marketing_v2_publication_site_origin o ON o.application_id=d.application_id
            WHERE h.logical_key>? ORDER BY h.logical_key LIMIT 24
            """,(r,n)->new SiteScan(r.getString(1),r.getString(2),r.getLong(3)),headCursor);
        for(var row:heads)try{
            transact(()->view(ledger.readAccepted(uuid(row.app()),row.company()),get(row.app()).orElseThrow()));
        }catch(RuntimeException retry){diagnostic(retry);}
        headCursor=heads.size()<24?"":heads.get(heads.size()-1).key();
        var losses=jdbc.queryForList("""
            SELECT loss_id FROM marketing_v2_publication_site_loss WHERE withdrawn_ms IS NULL AND loss_id>?
            ORDER BY loss_id LIMIT 24
            """,String.class,lossCursor);
        for(var id:losses)try{
            // 只确认已停止对外呈现的确切站内项；无等待三天，无解锁/删除。
            transact(()->jdbc.update("""
                UPDATE marketing_v2_publication_site_loss SET withdrawn_ms=?
                WHERE loss_id=? AND withdrawn_ms IS NULL AND loss_ms<=?
                """,clock.millis(),id,clock.millis()));
        }catch(RuntimeException retry){diagnostic(retry);}
        lossCursor=losses.size()<24?"":losses.get(losses.size()-1);
    }

    /** 真交接的只读取证：有权益断点而尚未落该展示确切处置，不允许把清单归为空。 */
    public static void requireKnownSiteLosses(JdbcTemplate jdbc,String app,long company,String display){
        var ledger=new PublicationApplicationLedger(Objects.requireNonNull(jdbc.getDataSource()),Clock.systemUTC());
        var accepted=ledger.readAccepted(uuid(app),company).value().evidence();
        if(!Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM marketing_v2_publication_site_head WHERE display_id=?)
            """,Boolean.class,display)))return;
        var rights=new SiteDisplayGrantContinuity(jdbc);long now=System.currentTimeMillis();int pos=0;
        for(var a:accepted.authorizations()){
            var count=jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_v2_publication_site_loss WHERE display_id=? AND position_no=?
                """,Integer.class,display,pos++);
            if(count==null||count==0&&rights.firstGap(accepted,a,now,false).isPresent())
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static void diagnostic(RuntimeException ex){
        org.slf4j.LoggerFactory.getLogger(AcceptedPublicationSiteDisplay.class)
                .warn("站内失权将在后续有界扫描重核：{}",ex.getClass().getSimpleName());
    }
    private static AuthzException missingOrigin(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private <T>T transact(java.util.function.Supplier<T> call){return Objects.requireNonNull(tx.execute(ignored->call.get()));}
    private static View hidden(Display d,String state){return new View(d.app(),d.id(),state,false,null,null,List.of());}
    private static ResponseEntity<ApiResponse<View>> ok(View v){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(v));}

    public record View(String applicationId,String displayId,String status,boolean canConfirm,String title,String body,List<Picture> images){}
    public record Picture(String assetId,long version,String contentHash,String displayHash){}
    private record Origin(long author,long store){}
    private record Display(String id,String app,String key,String command,String commandHash,String approval,long publisher,long shown){}
    private record Read(PublicationApplicationLedger.StoredAcceptance accepted,boolean canConfirm){}
    private record MaterialRow(int position,String work,long version,String src,String rendered,String grant){}
    private record SiteScan(String key,String app,long company){}
}
