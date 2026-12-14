package com.bkanent.listing.rpc;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingActualViewingCheckRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.ListingActualViewingRpcService;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.bkanent.listing.service.ListingActualViewingEligibility;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

@DubboService(serialization = "fastjson2ctor", preferSerialization = "fastjson2ctor")
public class ListingActualViewingRpcServiceImpl implements ListingActualViewingRpcService {
    private final ListingRagIdentity identity;
    private final ListingAuthorizationProperties properties;
    private final ListingActualViewingEligibility eligibility;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public ListingActualViewingRpcServiceImpl(ListingRagIdentity identity, ListingAuthorizationProperties properties,
                                              ListingActualViewingEligibility eligibility, JdbcTemplate jdbc,
                                              PlatformTransactionManager transactionManager) {
        this.identity = identity;
        this.properties = properties;
        this.eligibility = eligibility;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @Override
    public Result check(ListingActualViewingCheckRequest request, RagAuthEnvelope envelope, AuthzResponse authorization) {
        try (var ignored = identity.openActualViewingScope(request, envelope, authorization,
                properties.decodedAuthorityPublicKeys())) {
            return transaction.execute(status -> {
                // Serialize with approval before observing its time. Never hold a Listing lock over network I/O.
                if (jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",
                        Long.class, request.listingId()).isEmpty()) throw new RagException(RagErrorCode.FORBIDDEN);
                requireLive(envelope);
                return checkLocked(eligibility, request.requestId(), request.listingId(), request.occurredMs(), envelope, true);
            });
        } catch (AuthzException expired) {
            throw new RagException(expired.code() == AuthzErrorCode.EXPIRED
                    ? RagErrorCode.AUTHENTICATION_EXPIRED : RagErrorCode.FORBIDDEN);
        } catch (DataAccessException | org.springframework.transaction.TransactionException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }
    static Result checkLocked(ListingActualViewingEligibility eligibility, String requestId, long listingId,
                              long occurredMs, RagAuthEnvelope envelope, boolean approvalDayPolicy) {
        long observedMs = System.currentTimeMillis();
        var eligible = eligibility.check(listingId, occurredMs, approvalDayPolicy);
        // Approval can take this same lock in the very same millisecond.
        if (eligible.disposition() == ListingActualViewingEligibility.Disposition.ON_SALE_AT_CHECK
                && occurredMs >= observedMs) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        requireLive(envelope);
        return new Result(ListingActualViewingCheckRequest.VERSION, requestId, eligible.listingId(),
                eligible.listingVersion(), eligible.occurredMs(), Disposition.valueOf(eligible.disposition().name()));
    }

    static void requireLive(RagAuthEnvelope envelope) {
        AuthzRequestScope.requireOperation(ListingActualViewingCheckRequest.CUSTOMER_OPERATION);
        if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
    }
}
