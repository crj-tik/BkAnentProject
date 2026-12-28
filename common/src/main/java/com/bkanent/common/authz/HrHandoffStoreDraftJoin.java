package com.bkanent.common.authz;

import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** 只关联原站内 STORE SAVE 两端实际原证，不把作品、会话或渠道权限带入交接。 */
public final class HrHandoffStoreDraftJoin {
    private HrHandoffStoreDraftJoin(){}
    public static String bound(Target t,long listing,String run,String request,String root,String continuation,String initial,String resumed) {
        AuthzContract.check(t!=null&&listing>0&&id(run)&&id(request)&&id(root)&&id(continuation)
                &&hash(initial)&&hash(resumed),AuthzErrorCode.PERMISSION_DENIED);
        return HrHandoffCompletionEvidence.digest(String.join("\n","store-draft-handoff-join:v1",
                HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore()),Long.toString(listing),run,request,root,continuation,initial,resumed));
    }
    public static final String REVIEW_SWITCH="handoff.hr-rehearsal.linked-store-review-case-enabled";
    public static final String IMAGE_REVIEW="marketing.draft.submit-with-images";

    /** 只认原 SAVE v1 与真实首次送审冻结版；不从后来挑选或相近快照倒推原件。 */
    public static boolean exactFirstReview(String action,JsonNode original,JsonNode requested,JsonNode frozen){
        var base=original.path("ref");var submitted=requested.path("draft");var finalRef=frozen.path("ref");
        var selected=requested.path("selectedAssets");var attached=frozen.path("assetRefs");
        if(!base.isObject()||!base.equals(submitted)||!exactRevision(base,1)||!original.path("assetRefs").isArray()
                ||!original.path("assetRefs").isEmpty()||!selected.isArray()||!attached.isArray())return false;
        if("marketing.draft.submit".equals(action))return selected.isEmpty()&&original.equals(frozen);
        if(!IMAGE_REVIEW.equals(action)||!exactRevision(finalRef,2)||selected.isEmpty()||!selected.equals(attached)
                ||!base.path("contentId").equals(finalRef.path("contentId"))
                ||!original.path("title").equals(frozen.path("title"))||!original.path("body").equals(frozen.path("body"))
                ||!original.path("listingSnapshot").isObject()||!original.path("listingSnapshot").equals(frozen.path("listingSnapshot"))
                ||!hash(frozen.path("assetHash").textValue()))return false;
        return true;
    }
    private static boolean exactRevision(JsonNode ref,long n){
        var v=ref.path("revision");
        return v.isIntegralNumber()&&v.canConvertToLong()&&v.longValue()==n
                &&id(ref.path("contentId").textValue())&&hash(ref.path("contentHash").textValue());
    }
    /** 把原送审/决定/落账的双端回执承诺接在已有 SAVE 之后；不输出旧挑战、会话或实际内容。 */
    public record ReviewStep(String kind,String request,String receipt) {
        public ReviewStep {
            AuthzContract.check(("OPEN".equals(kind)||"DECISION".equals(kind)||"APPROVED".equals(kind))
                    &&hash(request)&&hash(receipt),AuthzErrorCode.PERMISSION_DENIED);
        }
    }
    public static String reviewPair(String original,long deadline,List<ReviewStep> steps) {
        AuthzContract.check(hash(original)&&deadline>0&&steps!=null,AuthzErrorCode.PERMISSION_DENIED);
        var shape=steps.stream().map(ReviewStep::kind).toList();
        AuthzContract.check(shape.equals(List.of("OPEN"))||shape.equals(List.of("OPEN","DECISION","APPROVED")),
                AuthzErrorCode.PERMISSION_DENIED);
        return HrHandoffCompletionEvidence.digest("store-draft-handoff-review-join:v1\n"+original+"\n"+deadline+"\n"
                +String.join("\n",steps.stream().map(s->s.kind()+":"+s.request()+":"+s.receipt()).toList()));
    }
    public static String listingPointer(Target t,long listing){
        AuthzContract.check(t!=null&&listing>0,AuthzErrorCode.PERMISSION_DENIED);
        return HrHandoffCompletionEvidence.digest("hr-original-active-listing:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+listing);
    }
    public static String marketingPointer(String listingPointer){
        AuthzContract.check(hash(listingPointer),AuthzErrorCode.PERMISSION_DENIED);
        return HrHandoffCompletionEvidence.digest("hr-marketing-draft-of-original-listing:v1\n"+listingPointer);
    }
    public record Link(String item,String listing,String pair) implements java.io.Serializable {
        public Link {AuthzContract.check(hash(item)&&hash(listing)&&hash(pair),AuthzErrorCode.PERMISSION_DENIED);}
        String line(){return item+":"+listing+":"+pair;}
    }
    /** 交易稿使用真实历史完成依据，不借 Agent STORE 原稿对偶或在售挂牌访问权。 */
    public static String completedListingPointer(Target t,long listing,long version,String basis){
        AuthzContract.check(t!=null&&listing>0&&version>=0&&basis!=null&&basis.matches("transfer-completion:[a-f0-9]{64}"),
                AuthzErrorCode.PERMISSION_DENIED);
        return HrHandoffCompletionEvidence.digest("hr-listing-original-completion-basis:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())
                +"\n"+listing+"\n"+version+"\n"+basis);
    }
    public static Link tradeDraftLink(String item,String completedFact){
        AuthzContract.check(hash(item)&&hash(completedFact),AuthzErrorCode.PERMISSION_DENIED);
        return new Link(item,completedFact,HrHandoffCompletionEvidence.digest("hr-independent-trade-draft-proof:v1\n"+completedFact+"\n"+item));
    }
    private static boolean tradeDraft(Link l){return l.equals(tradeDraftLink(l.item(),l.listing()));}
    public static Link completedWitness(String pointer){
        AuthzContract.check(hash(pointer),AuthzErrorCode.PERMISSION_DENIED);
        return new Link(pointer,pointer,HrHandoffCompletionEvidence.digest("hr-listing-completion-type-witness:v1\n"+pointer));
    }
    /** 本侧佣金办理见证与旧成交稿的只读见证严格分开。 */
    public static Link commissionWitness(String pointer){
        AuthzContract.check(hash(pointer),AuthzErrorCode.PERMISSION_DENIED);
        return new Link(pointer,pointer,HrHandoffCompletionEvidence.digest("hr-listing-commission-side:v1\n"+pointer));
    }
    public static Link signingWaitlistWitness(String pointer,SigningWaitlistQualification.Mode mode){
        AuthzContract.check(hash(pointer)&&mode!=null,AuthzErrorCode.PERMISSION_DENIED);
        return new Link(pointer,pointer,HrHandoffCompletionEvidence.digest("hr-listing-signing-waitlist-type-witness:v1\n"+mode.name()+"\n"+pointer));
    }
    public static SigningWaitlistQualification.Mode signingWaitlistMode(Link witness){
        for(var mode:SigningWaitlistQualification.Mode.values()){
            if(witness.equals(signingWaitlistWitness(witness.item(),mode)))return mode;
        }
        return null;
    }
    static void verifyCompletedCoverage(String version,List<Item> items,List<Link> links){
        AuthzContract.check(ordered(links).equals(links)&&coverage(links).equals(version)&&links.size()<=items.size()
                &&links.stream().map(Link::item).distinct().count()==links.size()
                &&links.stream().allMatch(l->(l.equals(completedWitness(l.item()))||signingWaitlistMode(l)!=null||l.equals(commissionWitness(l.item())))
                    &&items.stream().anyMatch(item->item.opaqueRef().equals(l.item()))),AuthzErrorCode.PERMISSION_DENIED);
    }
    public static String multiPointer(String listing,String pair){
        AuthzContract.check(hash(listing)&&hash(pair),AuthzErrorCode.PERMISSION_DENIED);
        return HrHandoffCompletionEvidence.digest("hr-multi-original-store-draft-item:v2\n"+listing+"\n"+pair);
    }
    public static List<Link> ordered(List<Link> links){
        return links.stream().sorted(java.util.Comparator.comparing(Link::item)).toList();
    }
    public static String coverage(List<Link> links){
        return HrHandoffCompletionEvidence.digest("hr-linked-store-draft-coverage:v2\n"+String.join("\n",ordered(links).stream().map(Link::line).toList()));
    }
    static void verifyCoverage(Family family,String revision,List<Item> items,List<Link> links){
        boolean tradeLinks=links.stream().anyMatch(HrHandoffStoreDraftJoin::tradeDraft);
        AuthzContract.check((family==Family.MARKETING_DRAFTS||family==Family.AGENT_RECOVERY_AND_OTHER_WORK)
            &&(!tradeLinks||family==Family.MARKETING_DRAFTS)&&(tradeLinks||links.size()>1)&&links.size()==items.size()&&ordered(links).equals(links)&&coverage(links).equals(revision)
            &&links.stream().map(Link::item).toList().equals(items.stream().map(Item::opaqueRef).toList())
            &&links.stream().map(Link::pair).distinct().count()==links.size(),AuthzErrorCode.PERMISSION_DENIED);
        if(family==Family.MARKETING_DRAFTS)
            AuthzContract.check(links.stream().allMatch(x->tradeDraft(x)||x.item().equals(multiPointer(x.listing(),x.pair()))),
                    AuthzErrorCode.PERMISSION_DENIED);
    }
    public static void requirePaired(List<SourceSeal> domains) {
        var marketing=exact(domains,Domain.MARKETING,Family.MARKETING_DRAFTS);
        var agent=exact(domains,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK);
        if(marketing.items().isEmpty()&&agent.items().isEmpty())return;
        var properties=exact(domains,Domain.LISTING,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK);
        requirePairedCuts(marketing,agent,properties);
    }
    static void requirePairedCuts(FamilyCut marketing,FamilyCut agent,FamilyCut properties){
        if(marketing==null||agent==null||properties==null||marketing.family()!=Family.MARKETING_DRAFTS
                ||agent.family()!=Family.AGENT_RECOVERY_AND_OTHER_WORK||properties.family()!=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK)
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if(marketing.items().isEmpty()&&agent.items().isEmpty())return;
        if(marketing.storeDraftLinks().stream().anyMatch(HrHandoffStoreDraftJoin::tradeDraft)){
            verifyCoverage(marketing.family(),marketing.coverageRevision(),marketing.items(),marketing.storeDraftLinks());
            var listing=properties.items();
            if(marketing.storeDraftLinks().stream().anyMatch(edge->listing.stream().filter(x->x.opaqueRef().equals(edge.listing())).count()!=1
                    ||tradeDraft(edge)!=properties.storeDraftLinks().contains(completedWitness(edge.listing()))))
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            var store=marketing.storeDraftLinks().stream().filter(x->!tradeDraft(x)).toList();
            if(store.size()!=agent.items().size())throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            if(store.size()<2){
                if(!agent.storeDraftLinks().isEmpty()||store.size()==1&&!store.get(0).pair().equals(agent.coverageRevision()))
                    throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }else{
                verifyCoverage(agent.family(),agent.coverageRevision(),agent.items(),agent.storeDraftLinks());
                if(!pairSet(store).equals(pairSet(agent.storeDraftLinks())))throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            return;
        }
        if(!marketing.storeDraftLinks().isEmpty()||!agent.storeDraftLinks().isEmpty()){
            verifyCoverage(marketing.family(),marketing.coverageRevision(),marketing.items(),marketing.storeDraftLinks());
            verifyCoverage(agent.family(),agent.coverageRevision(),agent.items(),agent.storeDraftLinks());
            // 双端各自验签全部实际源，再在原 Listing 权威清单逐个证明原挂牌；同房不同稿的 pair 仍各自独立。
            if(marketing.storeDraftLinks().size()!=agent.storeDraftLinks().size()
                ||marketing.storeDraftLinks().size()<2||!pairSet(marketing.storeDraftLinks()).equals(pairSet(agent.storeDraftLinks()))
                ||marketing.storeDraftLinks().stream().anyMatch(edge->properties.items().stream().filter(x->x.opaqueRef().equals(edge.listing())).count()!=1))
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            return;
        }
        // 旧单笔维持原签名与原挂牌关联，不拍平旧历史或向多个稿件复制原权限。
        if(marketing.items().size()!=1||agent.items().size()!=1||!marketing.coverageRevision().equals(agent.coverageRevision()))
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if(properties.items().stream().filter(item->marketing.items().get(0).opaqueRef().equals(marketingPointer(item.opaqueRef()))).count()!=1)
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    private static java.util.Set<String> pairSet(List<Link> links){
        return links.stream().map(x->x.listing()+":"+x.pair()).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
    private static FamilyCut exact(List<SourceSeal> domains,Domain domain,Family family){
        return domains.stream().filter(x->x.domain()==domain).flatMap(x->x.cuts().stream()).filter(f->f.family()==family)
                .reduce((a,b)->{throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);})
                .orElseThrow(()->new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE));
    }
    private static boolean id(String s){return s!=null&&s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static boolean hash(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
}
