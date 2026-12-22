package com.bkanent.marketing.campaign;

import com.bkanent.marketing.draft.AiImageClaims;
import com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.bkanent.marketing.campaign.PublicationApplicationV2.*;

/** 共享确切审核证据；站内展示不读取队列或把 ACK 当作展示。 */
final class AcceptedPublicationDraftProof {
    private AcceptedPublicationDraftProof() {}
    static Approved approved(JdbcTemplate jdbc,ObjectMapper json,ReviewedImageArtifacts artifacts,
                             PublicationApplicationAuthorization.ReadyForAtomicAcceptance p) {
        var d=p.input().draft();var s=p.source();
        var rows=jdbc.query("""
              SELECT a.approval_id,r.draft_json,a.confirmed_listing_snapshot_json
              FROM marketing_workflow_draft w JOIN marketing_workflow_draft_revision r
                ON w.content_id=r.content_id AND w.current_revision=r.revision_no
              JOIN marketing_workflow_draft_approval a ON a.content_id=r.content_id AND a.revision_no=r.revision_no
              JOIN marketing_workflow_draft_task t ON t.task_id=a.task_id
              WHERE r.content_id=? AND r.revision_no=? AND r.content_hash=? AND w.owner_user_id=?
                AND a.owner_user_id=w.owner_user_id AND t.owner_user_id=a.owner_user_id AND t.stage='DONE'
                AND t.action_name IN ('marketing.draft.submit','marketing.draft.submit-with-images',
                    'marketing.draft.submit-with-licensed-images') FOR UPDATE
              """,(rs,n)->new String[]{rs.getString(1),rs.getString(2),rs.getString(3)},d.contentId(),d.revision(),
                d.contentHash(),p.scope().applicantUserId());
        if(rows.size()!=1)throw conflict();
        var row=rows.get(0);var draft=parse(json,row[1]);var listing=parse(json,row[2]);var refs=draft.path("assetRefs");
        if(!d.equals(ref(draft.path("ref")))||!s.listingId().equals(listing.path("listingId").textValue())
                ||!s.version().equals(listing.path("listingVersion").textValue())||!s.digest().equals(listing.path("contentHash").textValue())
                ||!refs.isArray()||AiImageClaims.misrepresents(draft)||p.authorizations().isEmpty())throw conflict();
        var body=p.authorizations().get(0).material();
        if(body.slot()!=PublicationApplicationAuthorization.Slot.BODY||!body.contentHash().equals(hash(draft.path("body").asText()))
                ||p.authorizations().size()!=1+refs.size())throw conflict();
        for(int i=0;i<refs.size();i++){
            var expected=p.authorizations().get(i+1).material();var image=refs.get(i);
            if(expected.slot()!=PublicationApplicationAuthorization.Slot.IMAGE||!expected.workUuid().toString().equals(image.path("assetId").textValue())
                    ||expected.version()!=image.path("version").longValue()||!expected.contentHash().equals(image.path("contentHash").textValue())
                    ||!artifacts.isCurrent(new ImageRef(expected.workUuid(),expected.version(),expected.contentHash())))throw conflict();
        }
        List<String> hashes=refs.isEmpty()?List.of():artifacts.verifiedRenderedHashes(d.contentId(),d.revision(),draft);
        if(hashes.size()!=refs.size())throw conflict();
        return new Approved(row[0],hashes,draft);
    }

    static JsonNode parse(ObjectMapper json,String raw){
        try{return json.readTree(raw);}catch(JsonProcessingException malformed){throw denied();}
    }

    record Approved(String id,List<String> images,JsonNode draft) {}
}
