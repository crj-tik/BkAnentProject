package com.bkanent.common.rpc;

import com.bkanent.common.rag.RagAuthEnvelope;

import java.io.Serializable;
import java.util.Objects;

/** 只返回匹配结果及其服务端签名；缺失、归档和修订变化不区分。 */
public record ListingApprovalOwnerCheckReceipt(boolean matches, RagAuthEnvelope proof) implements Serializable {
    private static final long serialVersionUID = 1L;

    public ListingApprovalOwnerCheckReceipt {
        Objects.requireNonNull(proof);
    }
}
