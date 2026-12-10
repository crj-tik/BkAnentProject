package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.rag.ListingAppointmentHistoryRequest;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagException;

import java.io.Serializable;
import java.util.List;

public interface ListingAppointmentHistoryRpcService {
    Result history(ListingAppointmentHistoryRequest request, RagAuthEnvelope envelope, AuthzResponse authorization)
            throws RagException;

    record Result(int contractVersion, String requestId, String requestHash, List<Appointment> items,
                  String nextAfter) implements Serializable {
        public Result { items = List.copyOf(items); }
    }

    record Appointment(String appointmentId, long listingId, String status, long plannedMs, long createdMs,
                       Long cancelledMs) implements Serializable {}
}
