package com.bkanent.listing.rag;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagIndexOperation;
import com.bkanent.listing.entity.ListingEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/** KI-441。仅隔离候选使用已核定的合成源字段清单，无题目、答案或召回输入。 */
@Component
@Profile("t05-live-candidate & !local")
final class ListingProjectionSource {
    private static final String SHA = "c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc";
    private record Key(long id, long revision) { }
    private record Row(long id, long revision, RagIndexOperation operation, Map<String, String> fields) { }
    private final Map<Key, Row> history;

    ListingProjectionSource(@Value("${T05_LISTING_SOURCE}") String file) throws IOException, NoSuchAlgorithmException {
        var path = Path.of(file);
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path) || Files.size(path) > 131072) throw conflict();
        byte[] bytes = Files.readAllBytes(path);
        if (!SHA.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) throw conflict();
        var rows = new HashMap<Key, Row>();
        for (var row : new ObjectMapper().readValue(bytes, Row[].class)) {
            if (rows.put(new Key(row.id(), row.revision()), row) != null) throw conflict();
        }
        history = Map.copyOf(rows);
    }

    ListingEntity restore(long id, long revision, ListingEntity stored) {
        var row = history.get(new Key(id, revision));
        if (row == null || (stored == null) != (row.operation() == RagIndexOperation.DELETE)) throw conflict();
        if (stored == null) return null;
        var fields = row.fields();
        if (!Long.valueOf(id).equals(stored.getId()) || !Integer.valueOf(0).equals(stored.getDeleted())
                || !Objects.equals(stored.getTitle(), fields.get("title"))
                || !Objects.equals(stored.getAddress(), fields.get("address"))
                || !Objects.equals(stored.getLayout(), fields.get("layout"))
                || !Objects.equals(stored.getStatus(), fields.get("status"))
                || !Objects.equals(stored.getFloorLevel(), fields.get("floorLevel"))
                || !Objects.equals(stored.getDecoration(), fields.get("decoration"))
                || !Objects.equals(stored.getSchoolZone(), fields.get("schoolZone"))
                || !Objects.equals(stored.getTraffic(), fields.get("traffic"))
                || !Objects.equals(stored.getDescription(), fields.get("description"))
                || !Objects.equals(stored.getVerificationStatus(), fields.get("verificationStatus"))
                || stored.getImageUrls() != null || stored.getFloorPlanUrls() != null || stored.getVideoUrls() != null
                || fields.containsKey("ocrStatus") || !"PENDING".equals(stored.getOcrStatus())) throw conflict();

        // 只还原源中声明的小数位及缺省字段。不能修补变更后的数值，不能改动持久化实体。
        var projected = new ListingEntity();
        BeanUtils.copyProperties(stored, projected);
        projected.setArea(exact(stored.getArea(), fields.get("area")));
        projected.setTotalPrice(exact(stored.getTotalPrice(), fields.get("totalPrice")));
        projected.setOcrStatus(null);
        return projected;
    }

    private static BigDecimal exact(BigDecimal value, String text) {
        var source = new BigDecimal(text);
        if (value == null || value.compareTo(source) != 0) throw conflict();
        return value.setScale(source.scale(), RoundingMode.UNNECESSARY);
    }

    private static RagException conflict() {
        return new RagException(RagErrorCode.INDEX_CONFLICT, "listingProjectionSource");
    }
}
