package com.bkanent.common.rag;

import java.io.Serializable;

/** 只证明一笔原成交依据是否仍可开始使用，或已被独立作废；不返回成交原件。 */
public record ListingTradeCaseStatusCheck(String requestId, long company, long author, long listing,
                                         long listingVersion, String basisRef) implements Serializable {
    public ListingTradeCaseStatusCheck {
        RagContract.require(requestId != null && requestId.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                && company > 0 && author > 0 && listing > 0 && listingVersion >= 0
                && basisRef != null && basisRef.matches("transfer-completion:[0-9a-f]{64}"), "trade source");
    }
    /** recordedMs 为源端在原锁内的准入检查或确切作废时点；UNKNOWN 不返回时点。 */
    public record Status(String state, String confirmationId, long recordedMs) implements Serializable {
        public Status {
            RagContract.require(("ACTIVE".equals(state)||"UNKNOWN".equals(state)) ? confirmationId==null&&("ACTIVE".equals(state)?recordedMs>0:recordedMs==0)
                    : "VOID".equals(state)&&confirmationId!=null&&confirmationId.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                            &&recordedMs>0,"trade source state");
        }
    }
}
