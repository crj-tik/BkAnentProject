package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 仅供验收的成交双图契约参考，不是运行时 API 或审核授权。 */
final class CaseImageGroupContract {
    private static final String DOMAIN = "marketing.case.image-group:v1";

    private CaseImageGroupContract() {}

    record Scope(long owner, String draftId, long revision, String contentDigest, String listingVersion,
                 String basisRef) {}

    record Image(String candidateId, String imageUuid, long imageVersion, String imageHash, String previewSha256) {}

    record VerifiedImage(Scope scope, Image image, byte[] labeledPng) {}

    record Manifest(Scope scope, List<Image> images) {
        Manifest {
            images = List.copyOf(images);
        }
    }

    static Manifest prepare(Scope current, Scope selectedScope, List<Image> selection,
                            Map<String, VerifiedImage> fresh) {
        require(current.equals(selectedScope) && selection.size() == 2);
        var candidateIds = new HashSet<String>();
        var uuids = new HashSet<String>();
        for (var image : selection) {
            // 同一稿只能锁定这一次明确选择的两项；同图换版本仍然是重复选图。
            require(candidateIds.add(image.candidateId()) && uuids.add(image.imageUuid()));
            var verified = fresh.get(image.candidateId());
            require(verified != null && current.equals(verified.scope()) && image.equals(verified.image()));
            require(image.previewSha256().equals(AuthzCanonicalHash.bodyHash(verified.labeledPng())));
        }
        return new Manifest(current, selection);
    }

    static String digest(Manifest manifest) throws JsonProcessingException {
        var scope = manifest.scope();
        var values = new ArrayList<List<?>>();
        values.add(List.of(DOMAIN, scope.owner(), scope.draftId(), scope.revision(), scope.contentDigest(),
                scope.listingVersion(), scope.basisRef(), manifest.images().size()));
        for (int i = 0; i < manifest.images().size(); i++) {
            var image = manifest.images().get(i);
            values.add(List.of(i + 1, image.candidateId(), image.imageUuid(), image.imageVersion(),
                    image.imageHash(), image.previewSha256()));
        }
        // 仅数组、整数和 ASCII 标识，不依赖 JSON 对象的键顺序；图序号进入摘要。
        return AuthzCanonicalHash.bodyHash(new ObjectMapper().writeValueAsString(values)
                .getBytes(StandardCharsets.UTF_8));
    }

    static Manifest readEvidence(byte[] storedManifest, String expectedDigest, List<byte[]> storedPreviews,
                                 ObjectMapper json) throws java.io.IOException {
        var manifest = json.readValue(storedManifest, Manifest.class);
        require(manifest.images().size() == 2 && manifest.images().size() == storedPreviews.size());
        require(expectedDigest.equals(digest(manifest)));
        for (int i = 0; i < storedPreviews.size(); i++) {
            require(manifest.images().get(i).previewSha256().equals(AuthzCanonicalHash.bodyHash(storedPreviews.get(i))));
        }
        return manifest;
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("成交图组证据不匹配");
    }
}
