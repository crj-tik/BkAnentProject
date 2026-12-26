package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Instant;
import java.util.*;

/** Auth只从已真实验域签的原页按顺序重建旧清单根；半成品没有权威结果。 */
public final class HrHandoffManifestAccumulator {
    private final Target target;
    private final Map<Domain,Pin> pins;
    private final Map<Domain,UUID> expectedCaptures;
    private final long notBefore;
    private final EnumMap<Domain,Long> observations=new EnumMap<>(Domain.class);
    private final EnumMap<Domain,String> roots=new EnumMap<>(Domain.class);
    private final EnumMap<Family,FamilyCut> completed=new EnumMap<>(Family.class);
    private final Set<String> opaqueRefs=new HashSet<>();
    private int familyIndex,offset,total=-1;
    private String coverage;
    private final ArrayList<Item> items=new ArrayList<>();
    private final ArrayList<HrHandoffStoreDraftJoin.Link> links=new ArrayList<>();
    private boolean failed;
    public HrHandoffManifestAccumulator(Target target,Map<Domain,Pin> pins,Map<Domain,UUID> expectedCaptures,Instant notBefore){
        this.target=Objects.requireNonNull(target);this.pins=Map.copyOf(pins);this.expectedCaptures=Map.copyOf(expectedCaptures);this.notBefore=notBefore.getEpochSecond();
        if(!this.pins.keySet().equals(EnumSet.allOf(Domain.class))||!this.expectedCaptures.keySet().equals(EnumSet.allOf(Domain.class))
                ||Set.copyOf(this.expectedCaptures.values()).size()!=Domain.values().length||this.notBefore<=0||this.pins.values().stream()
                .map(p->Base64.getEncoder().encodeToString(p.key().getEncoded())).distinct().count()!=Domain.values().length)
            throw conflict();
    }
    public void accept(HrHandoffManifestPage page,Instant now){
        try{acceptExact(page,now);}
        catch(RuntimeException bad){failed=true;throw bad;}
    }
    private void acceptExact(HrHandoffManifestPage page,Instant now){
        if(failed||page==null||familyIndex>=Family.values().length||page.family()!=Family.values()[familyIndex]||page.from()!=offset)throw conflict();
        page.verify(target,pins.get(page.domain()),now);
        if(!expectedCaptures.get(page.domain()).equals(page.capture())||page.observed()<notBefore)throw conflict();
        var priorObserved=observations.putIfAbsent(page.domain(),page.observed());
        var priorRoot=roots.putIfAbsent(page.domain(),page.sourceRoot());
        if(priorObserved!=null&&priorObserved!=page.observed()||priorRoot!=null&&!priorRoot.equals(page.sourceRoot()))throw conflict();
        if(offset==0){total=page.total();coverage=page.coverage();}
        if(page.total()!=total||!coverage.equals(page.coverage()))throw conflict();
        String last=items.isEmpty()?"":items.get(items.size()-1).opaqueRef();
        for(var item:page.items()){
            if(last.compareTo(item.opaqueRef())>=0||!opaqueRefs.add(item.opaqueRef()))throw conflict();
            items.add(item);last=item.opaqueRef();
        }
        links.addAll(page.links());offset=Math.addExact(offset,page.items().size());
        if(!page.last())return;
        if(offset!=total)throw conflict();
        var cut=new FamilyCut(page.family(),coverage,items,links);
        if(completed.put(page.family(),cut)!=null)throw conflict();
        items.clear();links.clear();offset=0;total=-1;coverage=null;familyIndex++;
        if(familyIndex==Family.values().length||Family.values()[familyIndex].domain()!=page.domain()){
            var cuts=completed.values().stream().filter(f->f.family().domain()==page.domain()).toList();
            if(!sourceDigest(page.domain(),caseKey(target.source(),target.originalStore()),cuts).equals(page.sourceRoot()))throw conflict();
        }
    }
    public String finish(){return finishVerified().manifest();}
    /** 同次完整根/配对只计算一次；不可跨请求缓存真实业务证据。 */
    public record Verification(String manifest,List<FamilyCut> cuts){
        public Verification { cuts=List.copyOf(cuts); }
    }
    public Verification finishVerified(){
        var manifest=assembleCanonical();
        if(!target.manifestDigest().equals(digest(manifest)))throw conflict();
        return new Verification(manifest,List.copyOf(completed.values()));
    }
    private String assembleCanonical(){
        if(failed||familyIndex!=Family.values().length||completed.size()!=Family.values().length||roots.size()!=Domain.values().length)throw conflict();
        // 用原配对及同一 canonical 文本，不能用页摘要或新根替换原案。
        HrHandoffStoreDraftJoin.requirePairedCuts(completed.get(Family.MARKETING_DRAFTS),
                completed.get(Family.AGENT_RECOVERY_AND_OTHER_WORK),completed.get(Family.LISTING_APPOINTMENTS_AND_OTHER_WORK));
        var rows=new ArrayList<String>();
        rows.add("HR_CASE_SET_V1:"+caseKey(target.source(),target.originalStore()));
        for(var domain:Domain.values()){
            rows.add(domain.name()+":"+roots.get(domain));
            for(var cut:completed.values())if(cut.family().domain()==domain){
                rows.add(cut.family().name()+":"+cut.coverageRevision()+":"+cut.items().size());
                cut.items().forEach(i->rows.add(i.canonical()));
            }
        }
        return String.join("\n",rows);
    }

    /** 首次/新版尚无清单时，只采集实际源页形成待归档候选；不进入Auth的既有原根核验证明。 */
    public static final class InitialCapture {
        private final HrHandoffManifestAccumulator pages;
        public InitialCapture(HrHandoffCustomerOriginRpc.CaseSource source,long store,long proposedVersion,
                              Map<Domain,Pin> pins,Map<Domain,UUID> captures,Instant notBefore){
            pages=new HrHandoffManifestAccumulator(sourceChallenge(source,store,proposedVersion),pins,captures,notBefore);
        }
        public Target challenge(){return pages.target;}
        public void accept(HrHandoffManifestPage page,Instant now){pages.accept(page,now);}
        public InitialCandidate finish(){
            var manifest=pages.assembleCanonical();
            var target=new Target(pages.target.source(),pages.target.originalStore(),pages.target.version(),digest(manifest));
            return new InitialCandidate(target,manifest,Map.copyOf(pages.roots),pages.expectedCaptures,Map.copyOf(pages.observations),pages.notBefore,pages.pins);
        }
        public static Target sourceChallenge(HrHandoffCustomerOriginRpc.CaseSource source,long store,long proposedVersion){
            return new Target(source,store,proposedVersion,digest("hr-case-initial-source-only:v1\n"+caseKey(source,store)+"\n"+proposedVersion));
        }
    }
    /** 只有本类在四域真签页全部完成后创建候选；候选不是批准或业务执行权。 */
    public static final class InitialCandidate {
        private final Target target;
        private final String manifest;
        private final Map<Domain,String> sources;
        private final Map<Domain,UUID> captures;
        private final Map<Domain,Long> observations;
        private final long started;
        private final Map<Domain,Pin> pins;
        private InitialCandidate(Target target,String manifest,Map<Domain,String> sources,Map<Domain,UUID> captures,
                                 Map<Domain,Long> observations,long started,Map<Domain,Pin> pins){
            this.pins=Map.copyOf(pins);
            this.target=target;this.manifest=manifest;this.sources=Map.copyOf(sources);this.captures=Map.copyOf(captures);
            this.observations=Map.copyOf(observations);this.started=started;
        }
        public Target target(){return target;}
        public String manifest(){return manifest;}
        public Map<Domain,String> sources(){return sources;}
        public boolean matchesPins(Map<Domain,Pin> configured){return pins.equals(configured);}
        public boolean independentlySame(InitialCandidate later){
            return later!=null&&target.equals(later.target)&&manifest.equals(later.manifest)&&sources.equals(later.sources)&&pins.equals(later.pins)
                    &&Collections.disjoint(captures.values(),later.captures.values())&&later.started>=started
                    &&Arrays.stream(Domain.values()).allMatch(d->later.observations.get(d)>=observations.get(d));
        }
    }
    /** 只有完整原根和原配对复核成功后才可获得真实族内容。 */
    public List<FamilyCut> verifiedCuts(){
        return finishVerified().cuts();
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
