package com.bkanent.listing.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingAssetEntity;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.model.ListingCorrectionRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A validated field update and its audit representation. Sensitive values stay outside the audit JSON. */
final class ListingCorrection {
    private static final BigDecimal MAX_YUAN = new BigDecimal("99999999999999.99");
    private static final BigDecimal MAX_WAN = new BigDecimal("9999999999.999999");
    private static final BigDecimal MAX_AREA = new BigDecimal("99999999.99");
    final LambdaUpdateWrapper<ListingEntity> update = new LambdaUpdateWrapper<>();
    final ObjectNode history = JsonNodeFactory.instance.objectNode();
    final Map<AssetGroup, List<String>> assets = new EnumMap<>(AssetGroup.class);
    String certificate;
    BigDecimal oldYuan;
    BigDecimal newYuan;

    ListingCorrection(ListingEntity row, ListingCorrectionRequest request, boolean assetsOnly) {
        var fields = request.fields();
        if (fields.containsKey("askingPriceYuan") && fields.containsKey("totalPrice")) throw invalid("askingPriceYuan");
        for (var patch : fields.entrySet()) {
            String field = patch.getKey();
            JsonNode value = patch.getValue();
            var group = AssetGroup.forField(field);
            if (group != null) {
                assets.put(group, assetKeys(field, value));
                continue;
            }
            if (assetsOnly) throw invalid(field);
            switch (field) {
                // Echoed identity fields are separately checked against the locked row.
                case "brokerId", "ownerCustomerId" -> { }
                case "title" -> text(row, ListingEntity::getTitle, field, value, 128, true, false);
                case "address" -> text(row, ListingEntity::getAddress, field, value, 255, true, false);
                case "layout" -> text(row, ListingEntity::getLayout, field, value, 32, true, false);
                case "description" -> text(row, ListingEntity::getDescription, field, value, 4000, false, false);
                case "communityName" -> text(row, ListingEntity::getCommunityName, field, value, 128, false, false);
                case "districtCode" -> text(row, ListingEntity::getDistrictCode, field, value, 32, false, false);
                case "floorLevel" -> text(row, ListingEntity::getFloorLevel, field, value, 32, false, false);
                case "decoration" -> text(row, ListingEntity::getDecoration, field, value, 32, false, false);
                case "schoolZone" -> text(row, ListingEntity::getSchoolZone, field, value, 64, false, false);
                case "traffic" -> text(row, ListingEntity::getTraffic, field, value, 64, false, false);
                case "ownerName" -> text(row, ListingEntity::getOwnerName, field, value, 64, false, true);
                case "propertyCertificateUrl" -> text(row, ListingEntity::getPropertyCertificateUrl, field, value, 255, false, true);
                case "contractUrl" -> text(row, ListingEntity::getContractUrl, field, value, 255, false, true);
                case "area" -> {
                    BigDecimal area = positiveDecimal(field, value, 2, MAX_AREA);
                    if (different(row.getArea(), area)) {
                        update.set(ListingEntity::getArea, area);
                        difference("area", decimal(row.getArea()), decimal(area));
                    }
                }
                case "askingPriceYuan" -> price(row, positiveDecimal(field, value, 2, MAX_YUAN));
                case "totalPrice" -> price(row, positiveDecimal(field, value, 6, MAX_WAN).movePointRight(4));
                case "certificateNo" -> {
                    if (!value.isNull()) {
                        certificate = requiredText(field, value, 64);
                        protectedChange(field);
                    }
                }
                default -> throw invalid(field);
            }
        }
    }

    private void text(ListingEntity row, SFunction<ListingEntity, String> column, String field, JsonNode value,
                      int limit, boolean required, boolean protectedValue) {
        String next = value.isNull() && !required ? null : requiredText(field, value, limit);
        String prior = column.apply(row);
        if (!Objects.equals(prior, next)) {
            update.set(column, next);
            if (protectedValue) protectedChange(field); else difference(field, prior, next);
        }
    }

    private void price(ListingEntity row, BigDecimal yuan) {
        BigDecimal priorYuan = ListingConverter.askingPriceYuan(row);
        BigDecimal wan = yuan.movePointLeft(4);
        if (different(priorYuan, yuan)) {
            oldYuan = priorYuan;
            newYuan = yuan;
            update.set(ListingEntity::getAskingPriceYuan, yuan);
            difference("askingPriceYuan", decimal(priorYuan), decimal(yuan));
        }
        if (different(row.getTotalPrice(), wan)) {
            update.set(ListingEntity::getTotalPrice, wan);
            difference("totalPrice", decimal(row.getTotalPrice()), decimal(wan));
        }
    }

    private static BigDecimal positiveDecimal(String field, JsonNode value, int scale, BigDecimal max) {
        if (!value.isNumber()) throw invalid(field);
        BigDecimal number = value.decimalValue().stripTrailingZeros();
        if (number.signum() <= 0 || number.scale() > scale || number.compareTo(max) > 0) throw invalid(field);
        return number.setScale(scale);
    }

    private static String requiredText(String field, JsonNode value, int limit) {
        if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > limit) throw invalid(field);
        return value.textValue();
    }

    private static List<String> assetKeys(String field, JsonNode value) {
        if (!value.isArray() || value.size() > 100) throw invalid(field);
        var keys = new ArrayList<String>(value.size());
        var distinct = new HashSet<String>();
        for (JsonNode node : value) {
            String key = requiredText(field, node, 512).trim();
            // 兼容投影仍使用逗号分隔，拒绝无法无损表达的素材键。
            if (key.indexOf(',') >= 0 || !distinct.add(key)) throw invalid(field);
            keys.add(key);
        }
        if (String.join(",", keys).getBytes(StandardCharsets.UTF_8).length > 65535) throw invalid(field);
        return List.copyOf(keys);
    }

    void assetDifference(String field, List<ListingAssetEntity> before, List<ListingAssetEntity> after) {
        var change = history.putObject(field);
        var beforeIds = change.putArray("before");
        var afterIds = change.putArray("after");
        before.forEach(row -> beforeIds.add(row.getId().toString()));
        after.forEach(row -> afterIds.add(row.getId().toString()));
    }

    private void difference(String field, String before, String after) {
        history.putObject(field).put("before", before).put("after", after);
    }

    private void protectedChange(String field) {
        history.putObject(field).put("protected", true);
    }

    private static String decimal(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    private static boolean different(BigDecimal left, BigDecimal right) {
        return left == null || left.compareTo(right) != 0;
    }

    static RagException invalid(String field) {
        return new RagException(RagErrorCode.INVALID_ARGUMENT, field);
    }

    enum AssetGroup {
        IMAGE("imageUrls", "imageAssetIds", ListingEntity::getImageUrls),
        FLOOR_PLAN("floorPlanUrls", "floorPlanAssetIds", ListingEntity::getFloorPlanUrls),
        VIDEO("videoUrls", "videoAssetIds", ListingEntity::getVideoUrls);

        final String input;
        final String audit;
        final SFunction<ListingEntity, String> column;

        AssetGroup(String input, String audit, SFunction<ListingEntity, String> column) {
            this.input = input;
            this.audit = audit;
            this.column = column;
        }

        static AssetGroup forField(String field) {
            for (AssetGroup group : values()) {
                if (group.input.equals(field)) return group;
            }
            return null;
        }

        static AssetGroup forType(String type) {
            for (AssetGroup group : values()) {
                if (group.name().equals(type)) return group;
            }
            return null;
        }

        List<ListingAssetEntity> select(List<ListingAssetEntity> rows) {
            return rows.stream().filter(row -> name().equals(row.getAssetType())).toList();
        }
    }
}
