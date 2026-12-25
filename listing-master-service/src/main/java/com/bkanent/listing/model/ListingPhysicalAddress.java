package com.bkanent.listing.model;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.service.ListingDelistConflict;
import com.fasterxml.jackson.databind.JsonNode;

import java.text.Normalizer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 用户确认的真实结构化物理房源标识。显示标题/地址不作为身份；无可靠字段不猜。 */
public record ListingPhysicalAddress(String districtCode,String projectName,String projectAddress,String buildingNo,String unitNo,String roomNo) {
    public static final Set<String> NEW_FIELDS=Set.of("projectName","projectAddress","buildingNo","unitNo","roomNo");
    public ListingPhysicalAddress {
        districtCode=required("districtCode",districtCode,32);
        projectName=required("projectName",projectName,128);
        projectAddress=required("projectAddress",projectAddress,255);
        buildingNo=required("buildingNo",buildingNo,64);
        unitNo=required("unitNo",unitNo,64);
        roomNo=required("roomNo",roomNo,64);
        if("无单元".equals(buildingNo)||"无单元".equals(roomNo)) throw invalid("physicalIdentity");
    }
    public static ListingPhysicalAddress create(ListingUpsertRequest r) {
        return new ListingPhysicalAddress(r.districtCode(),r.projectName(),r.projectAddress(),r.buildingNo(),r.unitNo(),r.roomNo());
    }
    public static ListingPhysicalAddress complete(ListingEntity row,Map<String,JsonNode> fields) {
        return new ListingPhysicalAddress(value(fields,"districtCode",row.getDistrictCode()),value(fields,"projectName",row.getProjectName()),
                value(fields,"projectAddress",row.getProjectAddress()),value(fields,"buildingNo",row.getBuildingNo()),
                value(fields,"unitNo",row.getUnitNo()),value(fields,"roomNo",row.getRoomNo()));
    }
    private static String value(Map<String,JsonNode> fields,String name,String prior) {
        JsonNode value=fields.get(name);
        if(value==null) return prior;
        if(!value.isTextual()) throw invalid(name);
        return value.textValue();
    }
    private static String required(String field,String raw,int limit) {
        if(raw==null || raw.codePoints().anyMatch(Character::isISOControl)) throw invalid(field);
        String value=Normalizer.normalize(raw,Normalizer.Form.NFKC).strip().replaceAll("[\\p{Z}\\s]+"," ");
        if(value.isBlank() || value.length()>limit || value.codePoints().anyMatch(Character::isISOControl)) throw invalid(field);
        return value;
    }
    public String key() { return digest("listing-physical:v1",districtCode,projectName,projectAddress,buildingNo,unitNo,roomNo); }
    /** 精确地址相同但项目名称不同时拒绝歧义，不另造房号，不自动合并。 */
    public String addressGuardKey() { return digest("listing-physical-address-guard:v1",districtCode,projectAddress,buildingNo,unitNo,roomNo); }
    private static String digest(String domain,String... fields) {
        try {
            // 明确结构分隔，归一同一字段的等值格式；不按相似地址、姓名或自由文本合并。
            String separator=Character.toString((char)31);
            String exact=String.join(separator,fields).toLowerCase(Locale.ROOT);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((domain+separator+exact).getBytes(StandardCharsets.UTF_8)));
        } catch(java.security.NoSuchAlgorithmException unavailable) {throw new IllegalStateException(unavailable);}
    }
    public static com.bkanent.common.rpc.ListingProjectEvidence project(ListingEntity row) {
        if(row==null||row.getPhysicalIdentityKey()==null||row.getPhysicalAddressGuardKey()==null) return null;
        try {
            var address=new ListingPhysicalAddress(row.getDistrictCode(),row.getProjectName(),row.getProjectAddress(),
                    row.getBuildingNo(),row.getUnitNo(),row.getRoomNo());
            address.requireSame(row);
            return com.bkanent.common.rpc.ListingProjectEvidence.fromCanonicalAddress(
                    address.districtCode(),address.projectName(),address.projectAddress());
        } catch(RagException | ListingDelistConflict.Failure unavailable) {
            // 存量没有可核固定地址，保持原有普通查询，不猜项目或首次归属。
            return null;
        }
    }
    public void applyNew(ListingEntity row,String origin) {
        if(row.getPhysicalIdentityKey()!=null) throw ListingDelistConflict.PHYSICAL_IDENTITY_IMMUTABLE.failure();
        row.setDistrictCode(districtCode);row.setProjectName(projectName);row.setProjectAddress(projectAddress);
        row.setBuildingNo(buildingNo);row.setUnitNo(unitNo);row.setRoomNo(roomNo);
        row.setPhysicalIdentityKey(key());row.setPhysicalAddressGuardKey(addressGuardKey());row.setPhysicalIdentityOrigin(origin);
    }
    public void requireSame(ListingEntity row) {
        if(!Objects.equals(key(),row.getPhysicalIdentityKey())||!Objects.equals(addressGuardKey(),row.getPhysicalAddressGuardKey())) throw ListingDelistConflict.PHYSICAL_IDENTITY_IMMUTABLE.failure();
    }
    private static boolean ownsWrite(ListingEntity row) {
        return AuthzRequestScope.present() && AuthzRequestScope.hasOperation("listing.update.own") &&
                row.getOwnerUserId()!=null && Objects.equals(row.getOwnerUserId(),AuthzRequestScope.actorId()) &&
                row.getBrokerId()!=null && Objects.equals(row.getBrokerId(),AuthzRequestScope.businessIdentity("BROKER"));
    }
    public static boolean canEdit(ListingEntity row) {
        return row.getPhysicalIdentityKey()==null && ownsWrite(row) && ("PENDING_REVIEW".equals(row.getStatus())||"OFFLINE".equals(row.getStatus()));
    }
    public static boolean canConfirmSeller(ListingEntity row) {
        return row.getPhysicalIdentityKey()!=null && row.getSellerFirstActor()==null && row.getOwnerCustomerId()!=null && ownsWrite(row)
                && Set.of("PENDING_REVIEW","OFFLINE","ON_SALE").contains(row.getStatus());
    }
    private static RagException invalid(String field) {return new RagException(RagErrorCode.INVALID_ARGUMENT,field);}
}
