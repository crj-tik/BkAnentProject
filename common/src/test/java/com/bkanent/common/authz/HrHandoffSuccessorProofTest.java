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
        var items=new ArrayList<String>();
        items.add("HR_CASE_SET_V1:"+HrHandoffCompletionEvidence.caseKey(src,881));
        for(var d:Domain.values()){
            items.add(d.name()+":"+"6".repeat(64));
            for(var f:Family.values())if(f.domain()==d){
                items.add(f.name()+":"+"7".repeat(64)+":"+(f==family?"1":"0"));
                if(f==family)items.add(item.opaqueRef()+":"+item.versionDigest());
            }
        }
        String archive=String.join("\n",items);
        var prior=new Target(src,881,1,HrHandoffCompletionEvidence.digest(archive));
        assertTrue(HrHandoffAuthorityRpc.archivedMember(prior,archive,family,item));
        assertFalse(HrHandoffAuthorityRpc.archivedMember(prior,archive,Family.CUSTOMER_PROFILES,item));
        assertFalse(HrHandoffAuthorityRpc.archivedMember(prior,archive,family,new Item(item.opaqueRef(),"8".repeat(64))));
        assertFalse(HrHandoffAuthorityRpc.archivedMember(prior,archive+"\n",family,item));
    }
}
