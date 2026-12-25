package com.bkanent.common.rpc;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/** 实际固定房源派生的项目证据，不是另建楼盘主档，亦不开放房号或业主资料。 */
public record ListingProjectEvidence(String districtCode,String projectName,String projectAddress,
                                     String projectKey,String addressGuardKey) implements Serializable {
    public ListingProjectEvidence {
        if(!valid(districtCode,32)||!valid(projectName,128)||!valid(projectAddress,255)
                ||!key(districtCode,projectName,projectAddress).equals(projectKey)
                ||!guard(districtCode,projectAddress).equals(addressGuardKey))
            throw new IllegalArgumentException("Invalid project evidence");
    }

    private static boolean valid(String value,int limit) {
        return value!=null&&!value.isBlank()&&value.length()<=limit
                &&!value.codePoints().anyMatch(Character::isISOControl);
    }

    public static ListingProjectEvidence fromCanonicalAddress(String district,String name,String address) {
        return new ListingProjectEvidence(district,name,address,key(district,name,address),guard(district,address));
    }

    private static String key(String district,String name,String address) {
        return digest("listing-project:v1",district.toLowerCase(Locale.ROOT),name.toLowerCase(Locale.ROOT),address.toLowerCase(Locale.ROOT));
    }
    private static String guard(String district,String address) {
        return digest("listing-project-address-guard:v1",district.toLowerCase(Locale.ROOT),address.toLowerCase(Locale.ROOT));
    }
    public String proofHash(String requestHash,long listingId,String version) {
        if(requestHash==null||!requestHash.matches("[0-9a-f]{64}")||listingId<=0||version==null||version.isBlank())
            throw new IllegalArgumentException("Invalid project proof target");
        // 原签请求、精确房源和原业务版本共同绑定本次项目事实，显示内容不作为另一个可选择项目。
        return digest("listing-inquiry-project-proof:v1",requestHash,Long.toString(listingId),version,
                districtCode,projectName,projectAddress,projectKey,addressGuardKey);
    }
    private static String digest(String domain,String... fields) {
        try {
            var sha=MessageDigest.getInstance("SHA-256");
            sha.update(domain.getBytes(StandardCharsets.UTF_8));
            for(var field:fields) {
                var bytes=field.getBytes(StandardCharsets.UTF_8);
                sha.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                sha.update(bytes);
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch(java.security.NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }
}
