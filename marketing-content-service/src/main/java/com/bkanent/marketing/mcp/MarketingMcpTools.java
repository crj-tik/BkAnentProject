package com.bkanent.marketing.mcp;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.model.MarketingContentDTO;
import com.bkanent.common.marketing.campaign.CampaignConfirmRequest;
import com.bkanent.common.marketing.campaign.CampaignPlanPrepareRequest;
import com.bkanent.common.marketing.campaign.CampaignPlanResponse;
import com.bkanent.common.marketing.campaign.CampaignReceiptResponse;
import com.bkanent.common.marketing.campaign.CampaignTargetRequest;
import com.bkanent.common.marketing.campaign.MarketingContentDraftResponse;
import com.bkanent.common.marketing.campaign.MarketingContentDraftsResponse;
import com.bkanent.common.tool.McpTool;
import com.bkanent.marketing.campaign.CampaignDomainException;
import com.bkanent.marketing.campaign.CampaignLifecycleService;
import com.bkanent.marketing.service.MarketingAssetService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

@Component
public class MarketingMcpTools implements McpTool {

    private final MarketingAssetService marketingAssetService;
    private final CampaignLifecycleService campaignLifecycleService;
    private final ObjectMapper objectMapper;

    public MarketingMcpTools(MarketingAssetService marketingAssetService,
                             CampaignLifecycleService campaignLifecycleService,
                             ObjectMapper objectMapper) {
        this.marketingAssetService = marketingAssetService;
        this.campaignLifecycleService = campaignLifecycleService;
        this.objectMapper = objectMapper;
    }

    @Tool(description = "保存独立营销文案草稿。不会生成图片、送审或发布；如需图片，请另行调用有权的素材能力。")
    public MarketingContentDraftsResponse createMarketingContentDraft(
            @ToolParam(description = "Listing ID") Long listingId,
            @ToolParam(description = "Comma-separated platforms, e.g. 'douyin,wechat,xiaohongshu'") String platforms,
            @ToolParam(description = "Marketing copywriting text") String copywriting) {
        VerifiedDomainAuthorization.requireOperation("marketing.content.create.own");
        VerifiedDomainAuthorization.requireBrokerIdentity();
        String title = draftTitle(copywriting);
        List<String> platformList = parsePlatforms(platforms);
        // 文案独立保存；领域保存仍核真实房源，图片仅由独立授权的显式操作创建。
        List<MarketingContentDTO> contents = platformList.stream()
                .map(platform -> new MarketingContentDTO(null, listingId, platform, title, "TEXT", copywriting,
                        List.of(), null, null, 1, "DEFAULT", List.of("agent-generated"), "DRAFT", "DRAFT"))
                .toList();
        List<MarketingContentDTO> savedContents = marketingAssetService.saveContents(contents);
        List<MarketingContentDraftResponse> drafts = savedContents.stream()
                .map(content -> new MarketingContentDraftResponse(content.id(), content.platform(), content.status()))
                .toList();
        return new MarketingContentDraftsResponse(drafts);
    }

    @Tool(description = "为已审核通过的营销内容创建受权发布计划。此操作仅准备，不执行平台发布。")
    public CampaignPlanResponse prepareMarketingCampaign(Long contentId, String targetsJson, String brandAssetIds) {
        try {
            List<CampaignTargetRequest> targets = objectMapper.readValue(targetsJson, new TypeReference<>() { });
            List<Long> assets = brandAssetIds == null || brandAssetIds.isBlank() ? List.of()
                    : java.util.Arrays.stream(brandAssetIds.split(",")).map(String::trim).map(Long::parseLong).toList();
            return campaignLifecycleService.prepare(new CampaignPlanPrepareRequest(contentId, assets, targets, null));
        } catch (CampaignDomainException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalArgumentException("targetsJson or brandAssetIds is invalid", failure);
        }
    }

    @Tool(description = "Confirm the exact prepared plan snapshot. Call only after the user explicitly confirms this plan and its targets.")
    public CampaignReceiptResponse confirmMarketingCampaign(String planId, String requestId,
                                                             Integer expectedPlanVersion, String expectedSnapshotHash) {
        if (expectedPlanVersion == null) throw new IllegalArgumentException("expectedPlanVersion is required");
        return campaignLifecycleService.confirm(planId,
                new CampaignConfirmRequest(requestId, expectedPlanVersion, expectedSnapshotHash));
    }

    @Tool(description = "Read the publication receipt and per-target outcomes. A receipt is evidence of provider results, not a new publish request.")
    public CampaignReceiptResponse getMarketingCampaignReceipt(
            @ToolParam(description = "Receipt ID returned by confirmMarketingCampaign") String receiptId) {
        return campaignLifecycleService.getReceipt(receiptId);
    }

    @Tool(description = "Reconcile an OUTCOME_UNKNOWN result using the original attempt ID. This never creates or resends an attempt.")
    public CampaignReceiptResponse reconcileMarketingCampaignAttempt(
            @ToolParam(description = "Original attempt ID whose outcome is OUTCOME_UNKNOWN") String attemptId) {
        return campaignLifecycleService.reconcile(attemptId);
    }

    private static String draftTitle(String copywriting) {
        String headline = copywriting == null ? "" : copywriting.lines().map(MarketingMcpTools::visibleLine)
                .filter(line -> !line.isEmpty()).findFirst().orElse("");
        if (headline.isEmpty()) throw CampaignDomainException.invalid("文案不能为空");
        // 内容表标题非空且最多 128 个字符。只派生标题，原文逐字保留。
        return headline.substring(0, headline.offsetByCodePoints(0,
                Math.min(128, headline.codePointCount(0, headline.length()))));
    }

    private static String visibleLine(String line) {
        String text = line.strip();
        int start = 0;
        while (start < text.length()) {
            int cp = text.codePointAt(start);
            int type = Character.getType(cp);
            if (!Character.isSpaceChar(cp) && !Character.isWhitespace(cp)
                    && type != Character.FORMAT && type != Character.CONTROL && type != Character.SURROGATE
                    && type != Character.NON_SPACING_MARK && type != Character.ENCLOSING_MARK
                    && type != Character.COMBINING_SPACING_MARK && type != Character.UNASSIGNED) break;
            start += Character.charCount(cp);
        }
        return text.substring(start);
    }

    private List<String> parsePlatforms(String platforms) {
        if (platforms == null || platforms.isBlank()) {
            return List.of("douyin");
        }
        return Arrays.stream(platforms.split("[,，、\\s]+"))
                .filter(value -> value != null && !value.isBlank())
                .toList();
    }
}
