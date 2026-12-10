package com.bkanent.listing.rpc;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingAppointmentHistoryRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.ListingAppointmentHistoryRpcService;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.dao.DataAccessException;

import java.time.Instant;
import java.util.UUID;

@DubboService(serialization = "fastjson2ctor", preferSerialization = "fastjson2ctor")
public class ListingAppointmentHistoryRpcServiceImpl implements ListingAppointmentHistoryRpcService {
    private final ListingRagIdentity identity;
    private final ListingAuthorizationProperties properties;
    private final ListingAppointmentLifecycleService appointments;

    public ListingAppointmentHistoryRpcServiceImpl(ListingRagIdentity identity, ListingAuthorizationProperties properties,
                                                   ListingAppointmentLifecycleService appointments) {
        this.identity = identity;
        this.properties = properties;
        this.appointments = appointments;
    }

    @Override
    public Result history(ListingAppointmentHistoryRequest request, RagAuthEnvelope envelope, AuthzResponse authorization) {
        try (var ignored = identity.openAppointmentHistoryScope(request, envelope, authorization,
                properties.decodedAuthorityPublicKeys())) {
            var page = appointments.temporaryHistory(UUID.fromString(request.temporaryBuyerRef()), request.limit(), request.after());
            if (Instant.now().getEpochSecond() >= envelope.expiresAtEpochSecond()) {
                throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
            }
            var items = page.items().stream().map(item -> new Appointment(item.appointmentId(), item.listingId(),
                    item.status(), item.plannedAt().toEpochMilli(), item.createdAt().toEpochMilli(),
                    item.cancelledAt() == null ? null : item.cancelledAt().toEpochMilli())).toList();
            return new Result(request.contractVersion(), request.requestId(), RagCanonicalHash.requestHash(request), items, page.nextAfter());
        } catch (AuthzException denied) {
            throw new RagException(switch (denied.code()) {
                case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
                case INVALID_ARGUMENT -> RagErrorCode.INVALID_ARGUMENT;
                default -> RagErrorCode.FORBIDDEN;
            });
        } catch (DataAccessException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }
}
