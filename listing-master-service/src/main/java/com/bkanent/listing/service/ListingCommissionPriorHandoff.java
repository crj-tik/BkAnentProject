package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin;
import org.springframework.jdbc.core.JdbcTemplate;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import static com.bkanent.listing.service.ListingCommissionAuthority.*;
import static com.bkanent.listing.service.ListingSigningWaitlist.stamp;

/** 先交接未结交易、后办结生成佣金：只复用同一合同适用于该侧的实际生效证明，不凭邀请或历史经纪身份推断。 */
final class ListingCommissionPriorHandoff {
    private final JdbcTemplate jdbc;
    private final ListingHrPendingSigning signing;
    private final ListingHrReturnedSigning returned;
    private final ListingHrUnsignedSigning unsigned;
    private final ListingHrReturnedTransfer transfer;
    ListingCommissionPriorHandoff(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc central,Pin market,Pin listing,PrivateKey key,Clock clock){
        this.jdbc=jdbc;
        returned=new ListingHrReturnedSigning(jdbc,central,market,listing.id(),key,clock);
        unsigned=new ListingHrUnsignedSigning(jdbc,central,market,listing.id(),key,clock);
        signing=new ListingHrPendingSigning(jdbc,central,market,listing.id(),key,clock,true,true);
        transfer=new ListingHrReturnedTransfer(jdbc,central,market,listing.id(),key,clock,true);
    }
    record Origin(String kind,String ref,long version,String effect,String digest,long actor,long broker){}
    private record Deal(String approval,String hold,long revision,boolean dual,long seller,long draftOwner,long draftBroker){}
    private List<Origin> current(Target side){
        var rows=jdbc.query("""
            SELECT c.approval_id,c.hold_id,c.signing_revision,
              CASE WHEN cr.collaboration_id IS NULL THEN 0 ELSE 1 END,r.actor_user_id,d.actor_user_id,d.broker_id
            FROM listing_transfer_completion c JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.hold_id
            JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=c.listing_id
            LEFT JOIN listing_signing_collaboration_registration cr ON cr.signing_id=c.signing_id
            WHERE c.completion_id=? AND c.signing_id=? AND c.listing_id=? AND r.registered_company_id=?
            """,(r,n)->new Deal(r.getString(1),r.getString(2),r.getLong(3),r.getInt(4)==1,r.getLong(5),r.getLong(6),r.getLong(7)),
            side.completionRef(),side.signingId(),side.listingId(),side.companyId());
        if(rows.size()!=1)throw unavailable();
        var deal=rows.get(0);
        if(deal.dual()&&"BUYER".equals(side.feeSide())){
            // 已正式登记双经纪签约的原交接只授卖方；注册前买侧接手人已由真实日店票冻结为实际买侧。
            return List.of();
        }
        if(side.originalActor()!=deal.seller())throw unavailable();
        // 若首提的是接手人，草稿仍记录前人；只承认当前本人实际签约的正式桥及其完整中央证。
        var u=(deal.draftOwner()!=side.originalActor()||deal.draftBroker()!=side.originalBroker())?
            unsigned.inherited(side.listingId(),side.signingId(),side.originalActor(),side.originalBroker(),side.companyId()):null;
        if(u!=null&&deal.dual())throw unavailable();
        var z=returned.inherited(side.listingId(),UUID.fromString(side.signingId()),side.companyId());
        var a=signing.inherited(side.listingId(),UUID.fromString(side.signingId()),side.companyId());
        var b=transfer.inherited(side.listingId(),side.signingId(),side.companyId(),deal.approval(),deal.hold(),deal.revision());
        var result=new ArrayList<Origin>();var handler=new Handler(side.originalActor(),side.originalBroker());
        for(var m:java.util.stream.Stream.of(u,a,z,b).filter(Objects::nonNull).toList()){
            // 原退回过户的有效范围为单经纪；双经纪不借此把卖方操作权给买方。
            if(deal.dual()&&m.kind()!=ListingHrEffectMembership.Kind.PENDING_SIGNING)throw unavailable();
            var base=new Handler(m.original(),m.originalBroker());var next=new Handler(m.current(),m.broker());
            if(!handler.equals(base)&&!handler.equals(next))throw unavailable();
            String digest=stamp("原交易经办继承",side.commissionId(),side.signingId(),side.feeSide(),side.commissionDataHash(),
                m.kind(),m.listing(),m.stable(),m.item(),m.original(),m.originalBroker(),m.current(),m.broker(),m.store(),m.caseRef(),m.version(),m.target(),m.effect());
            result.add(new Origin(m.kind().name(),m.caseRef().toString(),m.version(),m.effect(),digest,m.current(),m.broker()));handler=next;
        }
        return List.copyOf(result);
    }
    void capture(Target t,ListingHrScopeAdmission scope){
        for(var e:current(t)){
            // 新责任在接手人未结清单也要受同一个中央围栏保护；不因冻结的是旧经纪就绕过接手人交接。
            scope.allowCommissionCreation(t.companyId(),e.actor(),e.actor());
            if(jdbc.update("""
                INSERT INTO listing_hr_commission_origin_handler(commission_id,source_kind,prior_case,prior_version,prior_effect,
                   source_digest,next_actor,next_broker) VALUES(?,?,?,?,?,?,?,?)
                """,t.commissionId(),e.kind(),e.ref(),e.version(),e.effect(),e.digest(),e.actor(),e.broker())!=1)throw unavailable();
        }
    }
    List<Origin> verified(Target t){
        var recorded=jdbc.query("""
            SELECT source_kind,prior_case,prior_version,prior_effect,source_digest,next_actor,next_broker
            FROM listing_hr_commission_origin_handler WHERE commission_id=? ORDER BY CASE source_kind WHEN 'UNSIGNED_SIGNING' THEN 0
                WHEN 'PENDING_SIGNING' THEN 1 WHEN 'RETURNED_SIGNING' THEN 2 WHEN 'RETURNED_TRANSFER' THEN 3 ELSE 4 END
            """,(r,n)->new Origin(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getLong(6),r.getLong(7)),t.commissionId());
        var present=current(t);
        if(!present.equals(recorded))throw unavailable();
        return recorded;
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
