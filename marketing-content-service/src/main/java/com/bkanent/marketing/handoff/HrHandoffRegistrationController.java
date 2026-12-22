package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.security.ServiceIdentityCrypto;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name=HrHandoffIngress.SWITCH,havingValue="true")
public final class HrHandoffRegistrationController {
    private static final String PENDING = "PENDING_SOURCE_VERIFICATION";
    private final Clock clock=Clock.systemUTC();
    private final PublicKey key;
    private final String keyId;
    private final long company;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    HrHandoffRegistrationController(JdbcTemplate jdbc,Environment environment) {
        if (!"127.0.0.1".equals(environment.getProperty("server.address")))
            throw new IllegalStateException("隔离 HR 发起入口只允许显式回环地址");
        keyId=environment.getRequiredProperty(HrHandoffIngress.KEY_ID);
        if (!keyId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")) throw new IllegalStateException("缺隔离 HR 专用 key ID");
        key=ServiceIdentityCrypto.decodePublicKey(environment.getRequiredProperty(HrHandoffIngress.PUBLIC_KEY));
        company=environment.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        if (company<1) throw new IllegalStateException("隔离 HR 只能对应本系统单一公司");
        this.jdbc=jdbc;
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(4);
    }

    @PostMapping(path=HrHandoffIngress.PATH,consumes=MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<ApiResponse<Result>> register(HttpServletRequest request) throws IOException {
        if (!"127.0.0.1".equals(request.getRemoteAddr()) || !request.getContextPath().isEmpty()
                || request.getHeader(HttpHeaders.AUTHORIZATION)!=null || request.getHeader(HttpHeaders.CONTENT_ENCODING)!=null)
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if (request.getContentLengthLong()>HrHandoffIngress.MAX_BYTES) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        byte[] wire=request.getInputStream().readNBytes(HrHandoffIngress.MAX_BYTES+1);
        var ticket=HrHandoffIngress.verify(wire,request.getMethod(),request.getRequestURI(),request.getQueryString(),keyId,key,clock.instant());
        var req=ticket.request();
        final Outcome outcome;
        try {
            outcome=Objects.requireNonNull(tx.execute(status->{
                var now=clock.instant();
                if (now.getEpochSecond()>=ticket.expiresAt()) throw new AuthzException(AuthzErrorCode.EXPIRED);
                try {
                    if (jdbc.update("INSERT INTO marketing_hr_handoff_nonce(caller,key_id,nonce_digest,expires_epoch) VALUES(?,?,?,?)",
                            HrHandoffIngress.CALLER,keyId,ticket.nonceDigest(),ticket.expiresAt())!=1)
                        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                } catch (DuplicateKeyException replay) { return new Outcome(null,AuthzErrorCode.REPLAY_DETECTED); }
                // 不查看人员是否仍在旧店，不从当前门店推断原属；只有业务证据齐全后的独立流程才能办结。
                jdbc.update("""
                        INSERT INTO marketing_hr_handoff_request(caller,external_request_id,case_ref,body_digest,reason_digest,company_id,
                            kind,outgoing_user_id,proposed_receiver_user_id,case_state,registered_ms)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE case_ref=case_ref
                        """,HrHandoffIngress.CALLER,req.requestId().toString(),UUID.randomUUID().toString(),req.digest(),
                        AuthzCanonicalHash.bodyHash(req.reason().getBytes(StandardCharsets.UTF_8)),company,
                        req.kind().name(),req.outgoing(),req.receiver(),PENDING,now.toEpochMilli());
                var row=jdbc.query("""
                        SELECT case_ref,body_digest,company_id,case_state FROM marketing_hr_handoff_request
                        WHERE caller=? AND external_request_id=? FOR UPDATE
                        """,(r,n)->new Stored(UUID.fromString(r.getString(1)),r.getString(2),r.getLong(3),r.getString(4)),
                        HrHandoffIngress.CALLER,req.requestId().toString());
                if (row.size()!=1 || !PENDING.equals(row.get(0).state())) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var old=row.get(0);
                // 技术随机数只接受一次；新随机数才允许按相同业务键和同一正文取原案。
                if (!req.digest().equals(old.digest()) || company!=old.company()) return new Outcome(null,AuthzErrorCode.CONTEXT_CONFLICT);
                if (clock.instant().getEpochSecond()>=ticket.expiresAt()) throw new AuthzException(AuthzErrorCode.EXPIRED);
                return new Outcome(old.caseRef(),null);
            }));
        } catch (DataAccessException | TransactionException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
        if (outcome.failure()!=null) throw new AuthzException(outcome.failure());
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(new Result(outcome.caseRef(),PENDING)));
    }

    public record Result(UUID caseRef,String state) { }
    private record Stored(UUID caseRef,String digest,long company,String state) { }
    private record Outcome(UUID caseRef,AuthzErrorCode failure) { }
}
