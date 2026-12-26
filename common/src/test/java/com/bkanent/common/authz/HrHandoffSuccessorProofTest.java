package com.bkanent.common.authz;

import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import org.junit.jupiter.api.Test;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class HrHandoffSuccessorProofTest {
    @Test void signedResultCannotChangeApplicabilityOrMoveToAnotherCase() throws Exception {
        var generator=KeyPairGenerator.getInstance("Ed25519");
        var listing=generator.generateKeyPair();var marketing=generator.generateKeyPair();
        var lp=new Pin("listing",listing.getPublic());var mp=new Pin("marketing",marketing.getPublic());
        var now=Instant.ofEpochSecond(1000);
        var base=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,UUID.randomUUID(),1,"1".repeat(64),
                "2".repeat(64),now,lp.id(),listing.getPrivate());
        var next=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,125,126,"3".repeat(64));
        var family=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        var member=new Item("4".repeat(64),"5".repeat(64));
        var query=HrHandoffEffectiveVisibilityRpc.SuccessorQuery.sign(base,next,881,42,family,member,listing.getPrivate());
        query.verify(lp,now);
        var mismatched=new HrHandoffEffectiveVisibilityRpc.SuccessorQuery(base,next,882,42,family,member,query.signature());
        assertThrows(AuthzException.class,()->mismatched.verify(lp,now));
        var proof=HrHandoffEffectiveVisibilityRpc.SuccessorProof.sign(query,false,now,mp.id(),marketing.getPrivate());
        proof.verifySuccessor(query,mp,now);
        assertFalse(proof.applies());
        var changed=new HrHandoffEffectiveVisibilityRpc.SuccessorProof(proof.query(),true,proof.issued(),proof.expires(),proof.keyId(),proof.signature());
        assertThrows(AuthzException.class,()->changed.verifySuccessor(query,mp,now));
        assertThrows(AuthzException.class,()->proof.verifySuccessor(mismatched,mp,now));
        assertThrows(AuthzException.class,()->proof.verifySuccessor(query,mp,now.plusSeconds(8)));
    }
    @Test void archivedLeafMustMatchFamilyVersionAndEntireSealedManifest() {
        var src=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,125,"3".repeat(64));
        var family=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        var item=new Item("4".repeat(64),"5".repeat(64));
        String archive=archive(src,881,java.util.Map.of(family,java.util.List.of(item)));
        var prior=new Target(src,881,1,HrHandoffCompletionEvidence.digest(archive));
        assertTrue(HrHandoffAuthorityRpc.archivedMember(prior,archive,family,item));
        assertFalse(HrHandoffAuthorityRpc.archivedMember(prior,archive,Family.CUSTOMER_PROFILES,item));
        assertFalse(HrHandoffAuthorityRpc.archivedMember(prior,archive,family,new Item(item.opaqueRef(),"8".repeat(64))));
        assertFalse(HrHandoffAuthorityRpc.archivedMember(prior,archive+"\n",family,item));
    }
    @Test void largeSingleCasePreservesTheSameCanonicalRootAndEveryFamily() {
        var src=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,125,"3".repeat(64));
        var first=new ArrayList<Item>();
        for(int i=1;i<=260;i++)first.add(new Item(String.format("%064x",i),"5".repeat(64)));
        var oneImage=new Item("e".repeat(64),"7".repeat(64));
        var archive=archive(src,881,java.util.Map.of(Family.CUSTOMER_PROFILES,first,Family.MARKETING_MATERIALS,java.util.List.of(oneImage)));
        var target=new Target(src,881,1,HrHandoffCompletionEvidence.digest(archive));
        var parsed=HrHandoffAuthorityRpc.parseManifest(target,archive);
        assertEquals(Family.values().length,parsed.size());
        assertEquals(261,parsed.stream().mapToInt(f->f.items().size()).sum());
        assertTrue(HrHandoffAuthorityRpc.archivedMember(target,archive,Family.CUSTOMER_PROFILES,first.get(259)));
        assertTrue(HrHandoffAuthorityRpc.archivedMember(target,archive,Family.MARKETING_MATERIALS,oneImage));
        assertFalse(HrHandoffAuthorityRpc.archivedMember(target,archive+"\n",Family.CUSTOMER_PROFILES,first.get(259)));
    }
    private static String archive(HrHandoffCustomerOriginRpc.CaseSource src,long store,java.util.Map<Family,? extends java.util.List<Item>> members){
        var rows=new ArrayList<String>();var key=HrHandoffCompletionEvidence.caseKey(src,store);
        rows.add("HR_CASE_SET_V1:"+key);
        for(var d:Domain.values()){
            var cuts=new ArrayList<FamilyCut>();
            for(var f:Family.values())if(f.domain()==d){
                var items=members.get(f);
                cuts.add(new FamilyCut(f,"7".repeat(64),items==null?java.util.List.of():items));
            }
            rows.add(d.name()+":"+HrHandoffCompletionEvidence.sourceDigest(d,key,cuts));
            for(var c:cuts){
                rows.add(c.family().name()+":"+c.coverageRevision()+":"+c.items().size());
                for(var item:c.items())rows.add(item.opaqueRef()+":"+item.versionDigest());
            }
        }
        return String.join("\n",rows);
    }

}
