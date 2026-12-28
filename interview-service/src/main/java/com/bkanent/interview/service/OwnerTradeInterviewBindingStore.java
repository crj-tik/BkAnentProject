package com.bkanent.interview.service;

import com.bkanent.common.interview.OwnerTradeInterview;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

@Repository
public class OwnerTradeInterviewBindingStore {
    private final JdbcTemplate jdbc;
    public OwnerTradeInterviewBindingStore(JdbcTemplate jdbc){this.jdbc=jdbc;}

    record Binding(long sessionId,long caseId,long actor,long broker,String requestId,String requestHash,
                   OwnerTradeInterview.Facts facts,long verifiedMs,long permissionRevision,long credentialEpoch){}
    Binding find(long actor,String requestId) {
        return one(jdbc.query("SELECT * FROM interview_owner_trade_binding WHERE creator_user_id=? AND request_id=?",
                this::map,actor,requestId));
    }
    Binding get(long sessionId) {
        return one(jdbc.query("SELECT * FROM interview_owner_trade_binding WHERE session_id=?",this::map,sessionId));
    }
    void insert(Binding b){
        var f=b.facts();
        jdbc.update("""
            INSERT INTO interview_owner_trade_binding(session_id,case_id,creator_user_id,company_id,broker_id,
              request_id,request_hash,listing_id,signing_id,completion_id,seller_profile_id,formal_attestation_id,
              identity_revision,original_source_ref,original_outcome,completed_ms,void_confirmation_id,voided_ms,
              verified_ms,permission_revision,credential_epoch)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,b.sessionId(),b.caseId(),b.actor(),f.companyId(),b.broker(),b.requestId(),b.requestHash(),
                f.listingId(),f.signingId().toString(),f.completionId().toString(),f.sellerProfileId(),f.attestationId(),
                f.identityRevision(),f.sourceRef(),f.outcome().name(),f.completedMs(),
                f.voidConfirmationId()==null?null:f.voidConfirmationId().toString(),f.voidedMs(),b.verifiedMs(),
                b.permissionRevision(),b.credentialEpoch());
    }
    private Binding map(ResultSet r,int n) throws SQLException {
        String voidId=r.getString("void_confirmation_id");
        var f=new OwnerTradeInterview.Facts(r.getLong("listing_id"),UUID.fromString(r.getString("signing_id")),
                UUID.fromString(r.getString("completion_id")),r.getLong("seller_profile_id"),r.getString("formal_attestation_id"),
                r.getLong("identity_revision"),r.getLong("company_id"),r.getLong("completed_ms"),
                voidId==null?null:UUID.fromString(voidId),r.getObject("voided_ms",Long.class),r.getString("original_source_ref"),
                OwnerTradeInterview.Outcome.valueOf(r.getString("original_outcome")));
        return new Binding(r.getLong("session_id"),r.getLong("case_id"),r.getLong("creator_user_id"),r.getLong("broker_id"),
                r.getString("request_id"),r.getString("request_hash"),f,r.getLong("verified_ms"),
                r.getLong("permission_revision"),r.getLong("credential_epoch"));
    }
    private Binding one(List<Binding> b){if(b.size()>1)throw new IllegalStateException("duplicate owner trade binding");return b.isEmpty()?null:b.get(0);}
}
