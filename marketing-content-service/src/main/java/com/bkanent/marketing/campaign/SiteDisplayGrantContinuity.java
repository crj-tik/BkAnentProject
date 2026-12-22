package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.bkanent.marketing.campaign.PublicationApplicationAuthorization.*;
import static com.bkanent.marketing.campaign.PublicationApplicationV2.*;

/** 作品＋受授人＋原确认渠道的连续权利证据。空档一旦出现，补授不会恢复旧展示。 */
final class SiteDisplayGrantContinuity {
    private final JdbcTemplate jdbc;
    SiteDisplayGrantContinuity(JdbcTemplate jdbc){this.jdbc=jdbc;}
    record Interval(String grant,long from,Long expiry,Long revoke){
        Long end() {
            if(expiry==null)return revoke;
            return revoke==null?expiry:Math.min(expiry,revoke);
        }
    }
    record Gap(String grant,long at) { }

    Optional<Gap> firstGap(ReadyForAtomicAcceptance p,Authorization authorization,long now) {
        return firstGap(p,authorization,now,true);
    }
    Optional<Gap> firstGap(ReadyForAtomicAcceptance p,Authorization authorization,long now,boolean lock) {
        var m=authorization.material();var g=authorization.grant();var scope=p.scope();
        if(g==null){
            if(m.creatorUserId()!=scope.applicantUserId()||m.origin().kind()!=OriginKind.INDEPENDENT_CREATION)throw denied();
            return Optional.empty();
        }
        String proof=m.slot()==Slot.BODY ? "p.grant_source_ref=? AND p.granted_by_user_id=?" : "p.grant_source_ref NOT LIKE 'body:%'";
        var args=new ArrayList<Object>(List.of(scope.companyId(),scope.applicantUserId(),m.workUuid().toString(),scope.channel()));
        if(m.slot()==Slot.BODY){args.add("body:"+m.contentHash());args.add(m.creatorUserId());}
        var rows=jdbc.query("""
            SELECT g.grant_id,g.valid_from_ms,g.expires_at_ms,g.revoked_at_ms,p.revoked_at_ms AS proof_revoke
            FROM marketing_publication_work_grant g JOIN marketing_publication_work_grant_proof p
              ON p.grant_id=g.grant_id AND p.company_id=g.company_id AND p.granted_by_user_id=g.approver_user_id
            WHERE g.company_id=? AND g.grantee_user_id=? AND g.work_uuid=? AND g.channel=?
              AND p.grant_authority_version>0 AND CHAR_LENGTH(TRIM(p.grant_source_ref))>0 AND
            """+proof+" ORDER BY g.valid_from_ms,g.grant_id LIMIT 257"+(lock?" FOR UPDATE":""),(r,n)->{
                var revoke=r.getObject(4,Long.class);
                if(!Objects.equals(revoke,r.getObject(5,Long.class)))throw unavailable();
                return new Interval(r.getString(1),r.getLong(2),r.getObject(3,Long.class),revoke);
            },args.toArray());
        if(rows.size()>256)throw unavailable();
        long start=p.checkedAt().toEpochMilli();
        var original=rows.stream().filter(r->r.grant().equals(g.grantId().toString())).findFirst().orElseThrow(SiteDisplayGrantContinuity::unavailable);
        if(original.from()!=g.validFrom().toEpochMilli()||!Objects.equals(original.expiry(),g.expiresAt()==null?null:g.expiresAt().toEpochMilli())
                ||(original.revoke()!=null&&original.revoke()<start))throw unavailable();
        return firstGap(rows,original.grant(),start,now);
    }

    static Optional<Gap> firstGap(List<Interval> rows,String confirmed,long from,long now){
        if(from>now)throw unavailable();
        long covered=from;
        String ending=confirmed;
        // [start,end) 区间首个断点就是起始失权；有独立权首尾相接时仍连续。
        for(var r:rows){
            if(r.from()>covered||r.from()>now)break;
            var end=r.end();
            if(end==null||end>now)return Optional.empty();
            if(end>covered){covered=end;ending=r.grant();}
        }
        return Optional.of(new Gap(ending,covered));
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
