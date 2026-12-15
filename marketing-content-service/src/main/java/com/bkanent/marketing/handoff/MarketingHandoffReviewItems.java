package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Item;
import com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Kind;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.Payload;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.SiteImage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;

/** 从原样归档生成逐项核对的窄引用，不签收、不颁发权限。 */
final class MarketingHandoffReviewItems {
    private MarketingHandoffReviewItems() { }

    static List<Item> from(Payload payload, Function<Object, String> digest) {
        var items = new ArrayList<Item>();
        payload.materials().forEach(row -> items.add(new Item(Kind.MATERIAL, row.ref(), digest.apply(row))));
        // 待审与同修订稿同算一项；摘要包含原审核回执，不拆成另一份事项。
        payload.tradeDrafts().forEach(row -> work(items, "TRADE_DRAFT:" + row.draftId(), row, digest));
        // 保存和审核候选的原命令不加行；原稿在同次归档只使用一个引用。
        payload.workflowSaves().forEach(row -> work(items, "WORKFLOW_DRAFT:" + row.outcome().content(), row, digest));
        payload.listingWork().forEach(row -> work(items, listingReference(row), row, digest));
        payload.caseWork().forEach(row -> work(items, caseReference(row), row, digest));
        // 站内截止按原失权事件绑定；同发布目标的不同失权事件必须各自可核对。
        payload.siteLoss().forEach(target -> target.affectedImages().forEach(image ->
                work(items, "SITE_LOSS:" + image.loss(),
                        new SiteReference(target.attempt(), target.receipt(), target.account(), image), digest)));
        // 已入队的失权按原图位单列，不把同图组所有项合成一张许可。
        MarketingHandoffQueueLossReceiptEvidence.project(payload).forEach(row -> work(items, row.ref(), row, digest));
        // 未知结果、待重新确认与已挂接未结束要分别入清单；后两类不冒充此次允许签收的结果核实。
        payload.externalResolution().forEach(row -> work(items,externalReference(row),row,digest));
        var keys = new HashSet<ItemKey>();
        for (Item item : items) {
            if (!keys.add(new ItemKey(item.kind(), item.ref()))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        return List.copyOf(items);
    }

    static String listingReference(com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Item row) {
        // 有尝试后用原消息键，保留原计划和结果状态在摘要中，不签候选号或重算消息键。
        return row.attempt() == null
                ? com.bkanent.marketing.campaign.PublicationHandoffBeforeSend.listingWaitingSubject(row)
                    .map(plan -> "LISTING_WAIT:" + plan)
                    .orElse("LISTING_MQ_PENDING:" + row.target().accountId() + ":" + row.target().contentId())
                : "LISTING_MQ:" + row.attempt().messageKey();
    }

    static String caseReference(com.bkanent.marketing.campaign.PublicationHandoffCaseLedger.Item row) {
        return row.attempt() == null
                ? com.bkanent.marketing.campaign.PublicationHandoffCaseLedger.waitingReceiptSubject(row)
                    .map(decision -> "CASE_WAIT:" + decision)
                    .orElse("CASE_MQ_PENDING:" + row.target().accountId() + ":" + row.target().contentId())
                : "CASE_MQ:" + row.attempt().messageKey();
    }

    static String externalReference(MarketingHandoffExternalResolution.Item item) {
        String kind=switch(item.state()) {
            case NEEDS_RESULT_VERIFICATION -> "EXTERNAL_RESULT";
            case NEEDS_NEW_RESEND_CONFIRMATION -> "EXTERNAL_RESEND_WAIT";
            case RESEND_LINKED_UNRESOLVED -> "EXTERNAL_RESEND_LINKED";
        };
        return kind+":"+item.attemptId();
    }

    private static void work(List<Item> items, String reference, Object row, Function<Object, String> digest) {
        items.add(new Item(Kind.OPEN_WORK, reference, digest.apply(row)));
    }

    private record ItemKey(Kind kind, String reference) { }
    record SiteReference(String attempt, String receipt, long account, SiteImage image) {
        boolean sameEpisode(SiteReference current) {
            // 是否已到期由时钟派生；越过原截止不重写原期限，也不把待处置改成办结。
            return new SiteReference(current.attempt, current.receipt, current.account,
                    current.image.withDue(image.due())).equals(this);
        }
    }
}
