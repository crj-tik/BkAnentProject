package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.customer.model.CustomerRegistrationRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
public class CustomerPersonRegistrationService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CustomerManagementService profiles;
    private final CustomerTemporaryBuyerService temporary;
    private final CustomerIdentityAttestationService identity;

    public CustomerPersonRegistrationService(JdbcTemplate jdbc,ObjectMapper json,CustomerManagementService profiles,
            CustomerTemporaryBuyerService temporary,CustomerIdentityAttestationService identity) {
        this.jdbc=jdbc;this.json=json;this.profiles=profiles;this.temporary=temporary;this.identity=identity;
    }

    public record Receipt(String receiptId,String roleCode,String status,Long sourceProfileId,
                          String temporaryBuyerRef,Instant recordedAt) {}
    private record Row(byte[] hash,String role,String mode,long broker,String id,String state,Long profile,String temporary,Long at) {}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}

    @Transactional(rollbackFor=Exception.class)
    public Receipt register(CustomerRegistrationRequest input) {
        String operation=operation(input);
        AuthzRequestScope.requireOperation(operation);
        long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
        byte[] hash=digest(input);
        // 原请求唯一，变参不重放。本地业务与原回执共用同一个事务。
        jdbc.update("""
            INSERT INTO customer_person_registration_receipt(actor_user_id,request_id,request_hash,role_code,mode_code,broker_id,receipt_id)
            VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE request_id=request_id
            """,actor,input.requestId(),hash,input.roleCode(),input.mode(),broker,UUID.randomUUID().toString());
        var rows=jdbc.query("""
            SELECT request_hash,role_code,mode_code,broker_id,receipt_id,result_state,source_profile_id,temporary_buyer_ref,recorded_ms
            FROM customer_person_registration_receipt WHERE actor_user_id=? AND request_id=? FOR UPDATE
            """,(r,n)->new Row(r.getBytes(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6),
                r.getObject(7,Long.class),r.getString(8),r.getObject(9,Long.class)),actor,input.requestId());
        if(rows.size()!=1) throw conflict();
        Row row=rows.get(0);
        if(!MessageDigest.isEqual(row.hash(),hash) || !row.role().equals(input.roleCode()) || !row.mode().equals(input.mode())
                || row.broker()!=broker) throw conflict();
        if(row.state()!=null) {
            // 已登记的原回执并非再执行资格，每次仍核本人实际源与当前操作。
            if(row.profile()!=null) identity.requireRegistrationSource(row.profile(),row.role(),operation);
            else if(row.temporary()==null || jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer_temporary_buyer_owner WHERE buyer_ref=? AND owner_user_id=? AND broker_id=?
                """,Integer.class,row.temporary(),actor,broker)!=1) throw conflict();
            AuthzRequestScope.requireOperation(operation);
            return result(row);
        }
        Long source=null;String temp=null;String state;
        switch(input.mode()) {
            case "ORDINARY" -> {
                var created=profiles.createProfile(input.profile());
                source=created.id();state="ORDINARY_REGISTERED";
                identity.requireRegistrationSource(source,input.roleCode(),operation);
            }
            case "TEMPORARY" -> {
                var verified=temporary.verify(new CustomerTemporaryBuyerService.Verification(input.requestId(),input.name(),input.telephone(),input.originalChecked()));
                temp=verified.buyerRef(); state="TEMPORARY_CONTACT_CHECKED";
            }
            case "ATTEST" -> {
                source=input.sourceProfileId();
                state=identity.registerPersonIdentity(source,input.roleCode(),
                        new CustomerIdentityAttestationService.Check(input.name(),input.documentNumber(),input.originalChecked()));
            }
            default -> throw invalid();
        }
        long now=System.currentTimeMillis();
        AuthzRequestScope.requireOperation(operation);
        if(jdbc.update("""
            UPDATE customer_person_registration_receipt SET result_state=?,source_profile_id=?,temporary_buyer_ref=?,recorded_ms=?
            WHERE actor_user_id=? AND request_id=? AND result_state IS NULL
            """,state,source,temp,now,actor,input.requestId())!=1) throw conflict();
        return new Receipt(row.id(),row.role(),state,source,temp,Instant.ofEpochMilli(now));
    }

    private byte[] digest(CustomerRegistrationRequest input) {
        try {
            // 输入私有字段只能进入现有密钥 HMAC，不作明文摘要、日志或回执。
            return identity.registrationDigest(input.roleCode(),input.mode(),
                    json.writeValueAsString(input.profile()),Objects.toString(input.sourceProfileId(),""),
                    Objects.toString(input.name(),""),Objects.toString(input.telephone(),""),
                    Objects.toString(input.documentNumber(),""),Objects.toString(input.originalChecked(),""));
        } catch(JsonProcessingException ex) {throw invalid();}
    }

    private static String operation(CustomerRegistrationRequest input) {
        if(input==null || input.requestId()==null || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                || !("CUSTOMER".equals(input.roleCode()) || "OWNER".equals(input.roleCode())) || input.mode()==null) throw invalid();
        return switch(input.mode()) {
            case "ORDINARY" -> {
                if(input.profile()==null || !input.roleCode().equals(input.profile().profileType()) || input.sourceProfileId()!=null
                        || input.name()!=null || input.telephone()!=null || input.documentNumber()!=null || input.originalChecked()!=null) throw invalid();
                yield "customer.create";
            }
            case "TEMPORARY" -> {
                if(!"CUSTOMER".equals(input.roleCode()) || input.profile()!=null || input.sourceProfileId()!=null
                        || input.name()==null || input.telephone()==null || input.documentNumber()!=null || !Boolean.TRUE.equals(input.originalChecked())) throw invalid();
                yield CustomerTemporaryBuyerService.VERIFY;
            }
            case "ATTEST" -> {
                if(input.profile()!=null || input.sourceProfileId()==null || input.sourceProfileId()<=0
                        || input.name()==null || input.telephone()!=null || input.documentNumber()==null || !Boolean.TRUE.equals(input.originalChecked())) throw invalid();
                yield CustomerIdentityAttestationService.ATTEST;
            }
            default -> throw invalid();
        };
    }

    private static Receipt result(Row row) {
        if(row.at()==null || (row.profile()==null)==(row.temporary()==null)) throw conflict();
        // 已存在的正式身份只返回本次原源回执，不返回其他档案、经办或人ID。
        return new Receipt(row.id(),row.role(),row.state(),row.profile(),row.temporary(),Instant.ofEpochMilli(row.at()));
    }
}
