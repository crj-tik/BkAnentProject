package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.imagelabel.AiImageLabelService;
import java.io.IOException;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;

/** 已公开的确切衍生成品与独立营销许可相交；不改变原图、创作授权或历史展示。 */
@Component
@ConditionalOnProperty(name="marketing.publication.derivative-site.enabled",havingValue="true")
public final class DerivativeMarketingAssets {
    private final JdbcTemplate jdbc;
    private final RootDerivativeGrantService lineage;
    private final Clock clock=Clock.systemUTC();

    public DerivativeMarketingAssets(JdbcTemplate jdbc,RootDerivativeGrantService lineage) {
        this.jdbc=jdbc;this.lineage=lineage;
    }

    public RootDerivativeGrantService.DistinctWorkAuthor eligible(UUID image,long actor,Long company) {
        return eligible(image,actor,company,false);
    }

    // 仅既有本人待审读和原复核动作使用审核权限；新的素材选用、送审和申请仍须写权限。
    RootDerivativeGrantService.DistinctWorkAuthor eligibleForReview(UUID image,long actor,Long company) {
        return eligible(image,actor,company,true);
    }

    private RootDerivativeGrantService.DistinctWorkAuthor eligible(UUID image,long actor,Long company,boolean review) {
        if(!known(image))return null;
        var context=VerifiedDomainAuthorization.requireVerifiedContext().context();
        if(company==null||company<=0||!Objects.equals(context.companyId(),company)
                ||!context.actorId().equals(Long.toString(actor)))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        VerifiedDomainAuthorization.requireOperation(review?MarketingDraftWorkflowHandler.REVIEW:MarketingDraftWorkflowHandler.WRITE);
        RootDerivativeGrantService.DistinctWorkAuthor work;
        try {
            work=lineage.lockDistinctWorkAuthor(image,company,true);
        } catch(AuthzException denied) {
            if(denied.code()==AuthzErrorCode.PERMISSION_DENIED)return null;
            throw denied;
        }
        if(work==null||work.author()<=0)return null;
        if(work.author()==actor)return work;
        // 创作许可、图库可见或祖先发布许可都不是此用户对本件作品的营销许可。
        long now=clock.millis();
        boolean entitled=Boolean.TRUE.equals(jdbc.query("""
            SELECT 1 FROM marketing_publication_work_grant g JOIN marketing_publication_work_grant_proof p
              ON p.grant_id=g.grant_id AND p.company_id=g.company_id AND p.granted_by_user_id=g.approver_user_id
            WHERE g.company_id=? AND g.grantee_user_id=? AND g.work_uuid=? AND g.channel='XIAOHONGSHU'
              AND g.valid_from_ms<=? AND (g.expires_at_ms IS NULL OR g.expires_at_ms>?)
              AND g.revoked_at_ms IS NULL AND p.revoked_at_ms IS NULL
              AND p.grant_authority_version>0 AND CHAR_LENGTH(TRIM(p.grant_source_ref))>0 AND p.grant_source_ref NOT LIKE 'body:%'
            ORDER BY g.grant_id LIMIT 1 FOR UPDATE
            """,(org.springframework.jdbc.core.ResultSetExtractor<Boolean>)r->r.next(),company,actor,image.toString(),now,now));
        return entitled?work:null;
    }

    boolean known(UUID image) {
        return Boolean.TRUE.equals(jdbc.query("""
            SELECT 1 FROM marketing_root_derivative_draft WHERE image_uuid=?
            """,(org.springframework.jdbc.core.ResultSetExtractor<Boolean>)r->r.next(),image.toString()));
    }

    boolean exactFrozen(ImageRef image) {
        return image.version()==1&&Boolean.TRUE.equals(jdbc.query("""
            SELECT 1 FROM marketing_root_derivative_publication p WHERE p.image_uuid=? AND p.content_hash=?
              AND NOT EXISTS(SELECT 1 FROM marketing_draft_image_publication original WHERE original.image_uuid=p.image_uuid)
            """,(org.springframework.jdbc.core.ResultSetExtractor<Boolean>)r->r.next(),image.imageUuid().toString(),image.contentHash()));
    }

    byte[] frozenPng(ImageRef image) throws IOException {
        if(!exactFrozen(image))throw new IOException("Exact published derivative unavailable");
        byte[] bytes=jdbc.query("""
            SELECT png_bytes FROM marketing_root_derivative_publication WHERE image_uuid=? AND content_hash=?
            """,(org.springframework.jdbc.core.ResultSetExtractor<byte[]>)r->r.next()?r.getBytes(1):null,
            image.imageUuid().toString(),image.contentHash());
        if(bytes==null||bytes.length>AiImageLabelService.MAX_PNG_BYTES
                ||!image.contentHash().equals(DraftImageLibraryService.sha256(bytes)))
            throw new IOException("Exact published derivative bytes unavailable");
        return bytes;
    }
}
