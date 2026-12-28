package com.bkanent.listing.rag;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** H2 fixture alias using identical SHA-256 semantics to the target MySQL SHA2 function. */
public final class ListingRecoverySqlTestFunctions {
    private ListingRecoverySqlTestFunctions(){}
    public static String sha2(String text,int bits) throws Exception {
        if(text==null||bits!=256)return null;
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
