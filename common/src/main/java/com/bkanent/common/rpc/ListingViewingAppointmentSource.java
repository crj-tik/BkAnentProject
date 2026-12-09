package com.bkanent.common.rpc;

import java.io.Serializable;

public record ListingViewingAppointmentSource(int contractVersion, String requestId, String requestHash,
                                               long expiresAtEpochSecond, long buyerId) implements Serializable { }
