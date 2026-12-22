package com.bkanent.common.authz;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HrHandoffFirstStoreReviewTest {
    @Test
    void permitsOnlyExplicitFirstEditionWithExactOrderedAssetsSourceAndBody() {
        var json=new ObjectMapper();
        var original=json.createObjectNode().put("title","真实标题").put("body","经纪人确认正文").put("assetHash","0".repeat(64));
        original.putObject("listingSnapshot").put("listingVersion","listing-v3");
        var ref=original.putObject("ref").put("contentId","mwd-test").put("revision",1).put("contentHash","a".repeat(64));
        original.putArray("assetRefs");
        var request=json.createObjectNode();
        request.set("draft",ref.deepCopy());
        var assets=request.putArray("selectedAssets");
        assertThat(HrHandoffStoreDraftJoin.exactFirstReview("marketing.draft.submit",original,request,original)).isTrue();
        assets.addObject().put("assetId","asset-1").put("version",5).put("contentHash","b".repeat(64));
        assets.addObject().put("assetId","asset-2").put("version",1).put("contentHash","c".repeat(64));
        var result=original.deepCopy().put("assetHash","d".repeat(64));
        result.putObject("ref").put("contentId","mwd-test").put("revision",2).put("contentHash","e".repeat(64));
        result.set("assetRefs",assets.deepCopy());
        String action=HrHandoffStoreDraftJoin.IMAGE_REVIEW;
        assertThat(HrHandoffStoreDraftJoin.exactFirstReview(action,original,request,result)).isTrue();
        var reordered=request.deepCopy();
        reordered.putArray("selectedAssets").add(assets.get(1)).add(assets.get(0));
        assertThat(HrHandoffStoreDraftJoin.exactFirstReview(action,original,reordered,result)).isFalse();
        assertThat(HrHandoffStoreDraftJoin.exactFirstReview(action,original,request,result.deepCopy().put("body","别的正文"))).isFalse();
        var moved=result.deepCopy();
        moved.putObject("listingSnapshot").put("listingVersion","listing-v4");
        assertThat(HrHandoffStoreDraftJoin.exactFirstReview(action,original,request,moved)).isFalse();
        var later=result.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) later.path("ref")).put("revision",3);
        assertThat(HrHandoffStoreDraftJoin.exactFirstReview(action,original,request,later)).isFalse();
        assertThat(HrHandoffStoreDraftJoin.exactFirstReview("marketing.draft.submit",original,request,result)).isFalse();
    }
}
