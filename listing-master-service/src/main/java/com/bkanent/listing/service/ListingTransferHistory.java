package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** 交易历史只读投影，调用者必须先核实本笔当前权限；无原件链接或业务写权。 */
public final class ListingTransferHistory {
    private final JdbcTemplate jdbc;
    private final ListingTransferAttachments attachments;
    ListingTransferHistory(JdbcTemplate jdbc,ListingTransferAttachments attachments){this.jdbc=jdbc;this.attachments=attachments;}
    public record Material(String submissionId,long evidenceRevision,Instant reportedTransferredAt,String evidenceNote,String revisionReason,
                           Instant submittedAt,String contentDigest,long submittedByUserId,String status,ListingTransferEvidenceService.ReturnDetails returnDetails,
                           List<ListingTransferAttachments.Metadata> attachments){}
    public record Completion(String completionId,long listingId,String signingId,String submissionId,long evidenceRevision,
                             Instant transferredAt,Instant confirmedAt,String originalStatus,long confirmedByUserId,String reason){}
    public record VoidDetails(String proposalId,String proposalDigest,String completionDigest,String status,long proposedByUserId,Instant proposedAt,
                              String reason,Long confirmedByUserId,Instant confirmedAt,String confirmationId,boolean effectApplied,
                              boolean canInitiate,boolean canConfirm){}
    public record History(long listingId,String signingId,String registrationStatus,long registrationRevision,String approvalId,String holdId,
                          String listingStatus,long listingVersion,List<Material> materials,ListingTransferCompletionService.TerminationReceipt termination,
                          Completion completion,@JsonProperty("void") VoidDetails voidDetails,List<ListingTransferAuthorityHistory.Entry> authorizationHistory){
        @JsonProperty("canReadAttachments") public boolean canReadAttachments(){return true;}
    }
    private record Base(String status,long revision,String approval,String hold,String listingStatus,long listingVersion){}
    private record Row(String id,long revision,long transferred,String note,String reason,long submitted,String digest,long actor,
                       ListingTransferEvidenceService.ReturnDetails returned,boolean confirmed){}
    History read(long listing,UUID signing){
        String id=signing.toString();
        var base=jdbc.query("""
            SELECT r.status,r.registration_revision,a.approval_id,r.initial_hold_id,l.status,l.version
            FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
            JOIN listing_info l ON l.id=d.listing_id AND l.deleted=0
            JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id AND a.hold_id=r.initial_hold_id
            WHERE l.id=? AND r.signing_id=?
            """,(r,n)->new Base(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6)),listing,id);
        if(base.size()!=1)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var b=base.get(0);
        var rows=jdbc.query("""
            SELECT s.submission_id,s.evidence_revision,s.reported_transfer_ms,s.evidence_note,s.revision_reason,s.submitted_ms,s.content_digest,s.actor_user_id,
                   f.return_id,f.actor_user_id,f.reason,f.returned_ms,c.completion_id
            FROM listing_transfer_submission s
            LEFT JOIN listing_transfer_return f ON f.submission_id=s.submission_id AND f.listing_id=s.listing_id AND f.signing_id=s.signing_id AND f.evidence_revision=s.evidence_revision
            LEFT JOIN listing_transfer_completion c ON c.submission_id=s.submission_id AND c.listing_id=s.listing_id AND c.signing_id=s.signing_id AND c.content_digest=s.content_digest
            WHERE s.listing_id=? AND s.signing_id=? AND s.approval_id=? AND s.hold_id=?
            ORDER BY s.evidence_revision DESC
            """,(r,n)->new Row(r.getString(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),r.getLong(6),
                HexFormat.of().formatHex(r.getBytes(7)),r.getLong(8),r.getString(9)==null?null:new ListingTransferEvidenceService.ReturnDetails(
                    r.getString(9),r.getLong(10),r.getString(11),Instant.ofEpochMilli(r.getLong(12))),r.getString(13)!=null),
                listing,id,b.approval(),b.hold());
        var materials=rows.stream().map(r->new Material(r.id(),r.revision(),Instant.ofEpochMilli(r.transferred()),r.note(),r.reason(),
                Instant.ofEpochMilli(r.submitted()),r.digest(),r.actor(),r.confirmed()?"CONFIRMED":r.returned()!=null?"RETURNED":
                r==rows.get(0)?"SUBMITTED":"SUPERSEDED",r.returned(),attachments.read(r.id()))).toList();
        var terms=jdbc.query("""
            SELECT termination_id,revision_after,actor_user_id,reason,terminated_ms FROM listing_transfer_termination
            WHERE listing_id=? AND signing_id=? AND approval_id=? AND released_hold_id=?
            """,(r,n)->new ListingTransferCompletionService.TerminationReceipt(r.getString(1),listing,id,b.approval(),b.hold(),
            r.getLong(2),r.getLong(3),r.getString(4),Instant.ofEpochMilli(r.getLong(5)),"TERMINATED_BEFORE_COMPLETION"),listing,id,b.approval(),b.hold());
        var completed=jdbc.query("""
            SELECT completion_id,submission_id,evidence_revision,transferred_ms,confirmed_ms,actor_user_id,reason FROM listing_transfer_completion
            WHERE listing_id=? AND signing_id=? AND approval_id=? AND hold_id=?
            """,(r,n)->new Completion(r.getString(1),listing,id,r.getString(2),r.getLong(3),Instant.ofEpochMilli(r.getLong(4)),
                Instant.ofEpochMilli(r.getLong(5)),"TRANSFER_COMPLETED",r.getLong(6),r.getString(7)),listing,id,b.approval(),b.hold());
        Completion c=completed.stream().findFirst().orElse(null);
        VoidDetails v=c==null?null:jdbc.query("""
            SELECT p.proposal_id,p.proposal_digest,p.completion_digest,p.proposer_user_id,p.proposed_ms,r.reason,
              f.reviewer_user_id,f.confirmed_ms,f.confirmation_id,e.confirmation_id
            FROM listing_transfer_void_request p LEFT JOIN listing_transfer_void_reason r ON r.proposal_id=p.proposal_id
            LEFT JOIN listing_transfer_void_confirmation f ON f.proposal_id=p.proposal_id AND f.completion_id=p.completion_id
            LEFT JOIN listing_transfer_void_effect e ON e.confirmation_id=f.confirmation_id AND e.completion_id=f.completion_id
            WHERE p.completion_id=?
            """,(r,n)->new VoidDetails(r.getString(1),HexFormat.of().formatHex(r.getBytes(2)),HexFormat.of().formatHex(r.getBytes(3)),
                r.getString(9)==null?"PENDING_REVIEW":"VOID_CONFIRMED",r.getLong(4),Instant.ofEpochMilli(r.getLong(5)),r.getString(6),
                r.getObject(7,Long.class),r.getObject(8,Long.class)==null?null:Instant.ofEpochMilli(r.getLong(8)),r.getString(9),r.getString(10)!=null,false,false),
                c.completionId()).stream().findFirst().orElse(null);
        return new History(listing,id,b.status(),b.revision(),b.approval(),b.hold(),b.listingStatus(),b.listingVersion(),materials,
                terms.stream().findFirst().orElse(null),c,v,ListingTransferAuthorityHistory.read(jdbc,listing,id));
    }
}
