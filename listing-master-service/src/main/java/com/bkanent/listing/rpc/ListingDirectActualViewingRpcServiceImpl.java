package com.bkanent.listing.rpc;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingDirectActualViewingCheckRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.ListingActualViewingRpcService.Result;
import com.bkanent.common.rpc.ListingDirectActualViewingRpcService;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.bkanent.listing.service.ListingActualViewingEligibility;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@DubboService(serialization = "fastjson2ctor", preferSerialization = "fastjson2ctor")
public class ListingDirectActualViewingRpcServiceImpl implements ListingDirectActualViewingRpcService {
    private final ListingRagIdentity identity;
    private final ListingAuthorizationProperties properties;
    private final ListingActualViewingEligibility eligibility;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public ListingDirectActualViewingRpcServiceImpl(ListingRagIdentity identity, ListingAuthorizationProperties properties,
                                                    ListingActualViewingEligibility eligibility, JdbcTemplate jdbc,
                                                    PlatformTransactionManager manager) {
        this.identity = identity;
        this.properties = properties;
        this.eligibility = eligibility;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
    }

    @Override
    public Result check(ListingDirectActualViewingCheckRequest request, RagAuthEnvelope envelope,
                        AuthzResponse authorization) {
        try (var ignored = identity.openDirectActualViewingScope(request, envelope, authorization,
                properties.decodedAuthorityPublicKeys())) {
            return transaction.execute(status -> {
                var visible = jdbc.query("""
                        SELECT owner_user_id,broker_id,version FROM listing_info
                        WHERE id=? AND deleted=0 AND status='ON_SALE' FOR UPDATE
                        """, (r, n) -> new Source(r.getObject(1, Long.class), r.getObject(2, Long.class),
                        r.getObject(3, Long.class)), request.listingId());
                if (visible.size() != 1) throw new RagException(RagErrorCode.FORBIDDEN);
                ListingActualViewingRpcServiceImpl.requireLive(envelope);
                Source row = visible.get(0);
                // Same ownership precedence as the active Listing source. No caller-provided owner or broker.
                AuthzRequestScope.requireUserOrLegacyBrokerOwnership(row.owner(), row.broker(),
                        "listing.read", "listing.read.all");
                if (row.version() == null || row.version() < 0) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                if (row.version() != request.expectedListingVersion()) {
                    throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
                }
                // 临客复用签约自然日分类，但不跳过本人房源授权或确切版本核验。
                var result = ListingActualViewingRpcServiceImpl.checkLocked(eligibility, request.requestId(),
                        request.listingId(), request.occurredMs(), envelope, true);
                AuthzRequestScope.requireUserOrLegacyBrokerOwnership(row.owner(), row.broker(),
                        "listing.read", "listing.read.all");
                return result;
            });
        } catch (AuthzException denied) {
            throw new RagException(denied.code() == AuthzErrorCode.EXPIRED
                    ? RagErrorCode.AUTHENTICATION_EXPIRED : RagErrorCode.FORBIDDEN);
        } catch (DataAccessException | TransactionException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    private record Source(Long owner, Long broker, Long version) {}
}
