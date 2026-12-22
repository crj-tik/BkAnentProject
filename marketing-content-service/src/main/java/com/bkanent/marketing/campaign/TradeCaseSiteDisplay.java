package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.bkanent.marketing.campaign.PublicationApplicationV2.*;

@Component
@ConditionalOnProperty(name="marketing.publication.completed-case-site.enabled",havingValue="true")
class TradeCaseSiteDisplay {
    private final JdbcTemplate jdbc;
    private final MarketingHrInternalCaseMq authority;
    private final TradeCaseListingStatusClient listings;
    TradeCaseSiteDisplay(JdbcTemplate jdbc,MarketingHrInternalCaseMq authority,TradeCaseListingStatusClient listings){
        this.jdbc=jdbc;this.authority=authority;this.listings=listings;
    }
    record Display(String id,String approval,String command,String commandHash,String snapshot,long publisher,
                   long department,long company,long author,TradeCaseListingStatusClient.Source source,long shown){}
    record Access(MarketingHrInternalCaseMq.SiteApproval approval,boolean publisher){}

    boolean handles(String id){
        boolean trade=jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_internal_case_mq_approval WHERE decision_id=?",
                Integer.class,id)==1;
        if(trade&&jdbc.queryForObject("SELECT COUNT(*) FROM marketing_v2_publication_application WHERE application_id=?",
                Integer.class,id)>0)throw conflict();
        return trade;
    }
    AcceptedPublicationSiteDisplay.View show(String id,String key,String hash,Principal actor,String path){
        var a=authority.siteApproval(id);var c=a.consent();
        authority.requireSitePublisher(a);
        if(actor.actor()!=c.operator()||actor.company()!=c.company()||!Objects.equals(actor.department(),c.department()))throw denied();
        var saved=row(id);
        if(saved.isPresent()){
            var d=saved.get();
            if(!d.command().equals(key)||!d.commandHash().equals(hash))throw conflict();
            return view(a,d);
        }
        var evidence=authority.proveNewSite(a,key);
        var source=listings.source(c.draft(),c.revision(),c.author());
        var state=listings.status(c.company(),c.author(),source);
        if(!"ACTIVE".equals(state.state()))throw conflict();
        if(!actor.equals(scope(DEPT,"PUT",path)))throw denied();
        // 仅实际提交站内展现才登记发布人；旧 MQ 正回执绝不是展现的来源或必要条件。
        var display=new Display(UUID.randomUUID().toString(),id,key,hash,snapshot(a,evidence,source),actor.actor(),
                c.department(),c.company(),c.author(),source,state.recordedMs());
        if(jdbc.update("""
            INSERT INTO marketing_trade_case_site_display(display_id,decision_id,command_id,command_hash,snapshot_hash,
                publisher_id,department_id,company_id,author_id,listing_id,listing_version,basis_ref,shown_at_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,display.id(),id,key,hash,display.snapshot(),actor.actor(),c.department(),c.company(),c.author(),
            source.listing(),source.version(),source.basis(),display.shown())!=1)throw conflict();
        return view(a,display);
    }
    AcceptedPublicationSiteDisplay.View read(String id,String path){
        var access=allowed(id,path);var a=access.approval();var previous=row(id);
        if(previous.isPresent())return view(a,previous.get());
        return new AcceptedPublicationSiteDisplay.View(id,null,"NOT_DISPLAYED",
                access.publisher()&&canConfirm(a),null,null,List.of());
    }
    private boolean canConfirm(MarketingHrInternalCaseMq.SiteApproval a){
        var c=a.consent();
        var status=listings.status(c.company(),c.author(),listings.source(c.draft(),c.revision(),c.author()));
        if(!"ACTIVE".equals(status.state()))return false;
        try{
            authority.proveNewSite(a,a.decision().id());
            return true;
        }catch(AuthzException reason){
            if(reason.code()==AuthzErrorCode.PERMISSION_DENIED||reason.code()==AuthzErrorCode.CONTEXT_CONFLICT
                    ||reason.code()==AuthzErrorCode.EXPIRED)return false;
            throw reason;
        }
    }
    Optional<byte[]> pixels(String id,String display,String asset,String path){
        var a=allowed(id,path).approval();var d=row(id);
        if(d.isEmpty()||!d.get().id().equals(display))return Optional.empty();
        var v=view(a,d.get());
        if(v.images().stream().noneMatch(x->x.assetId().equals(asset)))return Optional.empty();
        var evidence=authority.siteEvidence(a);
        var item=evidence.pictures().stream().filter(x->x.asset().equals(asset)).findFirst().orElseThrow();
        byte[] bytes=authority.siteImage(a,item);
        allowed(id,path);
        return view(a,d.get()).images().stream().anyMatch(x->x.assetId().equals(asset))?Optional.of(bytes):Optional.empty();
    }
    private Access allowed(String id,String path){
        var a=authority.siteApproval(id);var c=a.consent();
        long actor=AuthzRequestScope.actorId();
        var p=scope(actor==c.author()?WRITE:DEPT,"GET",path);
        if(p.company()!=c.company())throw denied();
        if(actor==c.author())return new Access(a,false);
        authority.requireSitePublisher(a);
        return new Access(a,true);
    }
    private AcceptedPublicationSiteDisplay.View view(MarketingHrInternalCaseMq.SiteApproval a,Display d){
        var c=a.consent();var p=authority.siteEvidence(a);
        if(!d.approval().equals(a.decision().id())||d.publisher()!=c.operator()||d.company()!=c.company()
                ||d.department()!=c.department()||d.author()!=c.author()||!d.snapshot().equals(snapshot(a,p,d.source())))
            throw conflict();
        // 交易作废只通知、不自动下架；原确切许可的独立撤回/到期仍分别拦正文或对应 PNG。
        if(!authority.hasSiteRight(a,p,0))
            return new AcceptedPublicationSiteDisplay.View(d.approval(),d.id(),"WITHDRAWN",false,null,null,List.of());
        var images=p.pictures().stream().filter(x->authority.hasSiteRight(a,p,x.position()))
                .map(x->new AcceptedPublicationSiteDisplay.Picture(x.asset(),x.version(),x.originalHash(),x.pngHash())).toList();
        return new AcceptedPublicationSiteDisplay.View(d.approval(),d.id(),
                images.size()==p.pictures().size()?"VISIBLE":"PARTIALLY_WITHDRAWN",false,p.title(),p.body(),images);
    }
    static String snapshot(MarketingHrInternalCaseMq.SiteApproval a,MarketingHrInternalCaseMq.SiteEvidence p,
                           TradeCaseListingStatusClient.Source s){
        var c=a.consent();
        var ordered=p.pictures().stream().map(i->MarketingHrInternalCaseMq.digest(i.position(),i.asset(),i.version(),
                i.originalHash(),i.pngHash())).collect(java.util.stream.Collectors.joining(":"));
        return MarketingHrInternalCaseMq.digest("trade-case-site:v1",c.company(),c.department(),c.operator(),c.author(),
                c.draft(),c.revision(),c.packet(),c.confirmation(),a.decision().id(),a.decision().digest(),
                p.contentDigest(),hash(p.title()),hash(p.body()),ordered,s.listing(),s.version(),s.basis());
    }
    Optional<Display> row(String id){
        return jdbc.query("SELECT "+COLUMNS+" FROM marketing_trade_case_site_display WHERE decision_id=? FOR UPDATE",
                (r,n)->readRow(r),id).stream().findFirst();
    }
    static final String COLUMNS="""
        display_id,decision_id,command_id,command_hash,snapshot_hash,publisher_id,department_id,company_id,
        author_id,listing_id,listing_version,basis_ref,shown_at_ms
        """;
    static Display readRow(java.sql.ResultSet r)throws java.sql.SQLException{
        return new Display(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),
                r.getLong(7),r.getLong(8),r.getLong(9),
                new TradeCaseListingStatusClient.Source(r.getLong(10),r.getLong(11),r.getString(12)),r.getLong(13));
    }
    void verifyNotice(Display d) {
        var a=authority.siteApproval(d.approval());var c=a.consent();
        if(d.publisher()!=c.operator()||d.company()!=c.company()||d.department()!=c.department()||d.author()!=c.author()
                ||!d.snapshot().equals(snapshot(a,authority.siteEvidence(a),d.source())))throw conflict();
    }
}
