package com.bkanent.common.rag;

import java.io.Serializable;

/** 只核正式预约的本人咨询来源；不含预约计划、写命令或档案资料。 */
public record ListingViewingAppointmentEligibilityRequest(int contractVersion,String requestId,long listingId,
        long inquiryId,String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION=1;
    public static final String APPOINTMENT_READ="listing.viewing.appointment.read.own";

    public ListingViewingAppointmentEligibilityRequest {
        RagContract.require(contractVersion==VERSION,"contractVersion");
        RagContract.require(RagContract.text(requestId,"requestId").length()<=128,"requestId");
        RagContract.require(listingId>0 && inquiryId>0,"appointmentInquiry");
        RagContract.require(authorizationEvidenceHash!=null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
