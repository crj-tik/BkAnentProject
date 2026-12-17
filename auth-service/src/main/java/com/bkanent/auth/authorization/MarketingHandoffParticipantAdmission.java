package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.MarketingHandoffParticipantRead;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** 只核对已签本案双方，不给营销返回任何目录资料。 */
public final class MarketingHandoffParticipantAdmission {
    private MarketingHandoffParticipantAdmission() { }

    public static void requireCurrent(AuthorizationRepository repository,MarketingHandoffParticipantRead request,
            AuthzResponse ingress,long actor,Instant now) {
        var viewer=repository.snapshot(actor,now).orElseThrow(MarketingHandoffParticipantAdmission::denied);
        var receiver=actor==request.receiver()?viewer:repository.snapshot(request.receiver(),now).orElseThrow(MarketingHandoffParticipantAdmission::denied);
        var company=Long.valueOf(request.company());
        if (!"ACTIVE".equals(viewer.status()) || !"ACTIVE".equals(receiver.status())
                || viewer.permissionRevision()!=ingress.context().permissionRevision() || viewer.credentialEpoch()!=ingress.context().credentialEpoch()
                || !company.equals(viewer.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                || !company.equals(receiver.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                || !Long.valueOf(request.originalStore()).equals(receiver.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                || receiver.businessIdentities().get("BROKER")==null || !receiver.hasPermission("customer.inquiry.read.own",now)) throw denied();
        // 认证当前接手仍在原店，不把调离当作新流程；任何重叠门店均不签发。
        var at=Timestamp.from(now);
        var active=repository.jdbc().queryForList("""
                SELECT m.org_id FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id AND o.org_type='STORE'
                WHERE m.user_id=? AND m.status='ACTIVE' AND (m.valid_from IS NULL OR m.valid_from<=?)
                    AND (m.valid_until IS NULL OR m.valid_until>?) LIMIT 2
                """,Long.class,request.receiver(),at,at);
        if (!active.equals(List.of(request.originalStore()))) throw denied();
        // 原门店来自后台原案的已封存会员证据，再校验它仍对应原经办和同公司；不从当前门店倒推。
        Integer linked=repository.jdbc().queryForObject("""
                SELECT COUNT(*) FROM auth_work_store_membership_event e
                JOIN auth_org_membership m ON m.id=e.membership_id AND m.user_id=e.user_id AND m.org_id=e.store_org_id
                JOIN auth_org_unit o ON o.id=e.store_org_id AND o.parent_id=e.company_id AND o.org_type='STORE' AND o.status='ACTIVE'
                    AND o.store_business_id=e.store_business_id AND o.revision=e.store_org_revision
                WHERE e.membership_id=? AND e.event_slot='OPEN' AND e.user_id=? AND e.company_id=? AND e.store_org_id=?
                    AND e.event_at<=? AND e.valid_from<=?
                """,Integer.class,request.originalMembership(),request.outgoing(),request.company(),request.originalStore(),at,at);
        if (!Integer.valueOf(1).equals(linked)) throw denied();
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
