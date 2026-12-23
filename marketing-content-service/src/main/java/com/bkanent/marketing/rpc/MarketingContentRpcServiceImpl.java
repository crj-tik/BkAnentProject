package com.bkanent.marketing.rpc;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.model.MarketingContentDTO;
import com.bkanent.common.rpc.MarketingContentRpcService;
import com.bkanent.marketing.model.MarketingPublishStatusUpdateRequest;
import com.bkanent.marketing.service.MarketingAssetService;
import org.apache.dubbo.config.annotation.DubboService;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 营销内容 RPC 服务实现。
 */
@DubboService
public class MarketingContentRpcServiceImpl implements MarketingContentRpcService {

    private final MarketingAssetService marketingAssetService;

    public MarketingContentRpcServiceImpl(MarketingAssetService marketingAssetService) {
        this.marketingAssetService = marketingAssetService;
    }

    @Override
    public List<MarketingContentDTO> saveGeneratedContents(List<MarketingContentDTO> contents) {
        return marketingAssetService.saveContents(contents);
    }

    @Override
    public void bindGeneratedAssets(Long contentId,
                                    List<String> assetUrls,
                                    String coverImageUrl,
                                    String videoUrl,
                                    String updateMessage) {
        // 裸 RPC 或只有服务身份不能在授权前按内容编号查库。
        VerifiedDomainAuthorization.requireActorScope("marketing.assets.bind.own", "marketing.assets.bind.all");
        marketingAssetService.bindGeneratedAssets(contentId, assetUrls, coverImageUrl, videoUrl, updateMessage);
    }

    @Override
    public void updatePublishStatus(Long contentId,
                                    String publishStatus,
                                    String publishMessage,
                                    String externalPublishId,
                                    LocalDateTime publishTime) {
        throw com.bkanent.marketing.campaign.CampaignDomainException.legacyWriteDisabled(
                "remote publish status write is retired; campaign attempts own the publish state");
    }
}
