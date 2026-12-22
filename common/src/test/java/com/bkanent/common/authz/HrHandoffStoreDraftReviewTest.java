package com.bkanent.common.authz;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import com.bkanent.common.authz.HrHandoffStoreDraftJoin.ReviewStep;

class HrHandoffStoreDraftReviewTest {
    @Test void exactOriginalWaitingAndApprovedReceiptsAreDifferentAndFailOnBadSequence(){
        String save="a".repeat(64);
        var open=new ReviewStep("OPEN","b".repeat(64),"c".repeat(64));
        var decide=new ReviewStep("DECISION","d".repeat(64),"e".repeat(64));
        var finalProof=new ReviewStep("APPROVED","f".repeat(64),"0".repeat(64));
        var pending=HrHandoffStoreDraftJoin.reviewPair(save,5000,List.of(open));
        assertNotEquals(pending,HrHandoffStoreDraftJoin.reviewPair(save,5000,List.of(open,decide,finalProof)));
        assertNotEquals(pending,HrHandoffStoreDraftJoin.reviewPair(save,5001,List.of(open)));
        assertNotEquals(pending,HrHandoffStoreDraftJoin.reviewPair(save,5000,List.of(new ReviewStep("OPEN","b".repeat(64),"9".repeat(64)))));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.reviewPair(save,5000,List.of(open,decide)));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.reviewPair(save,5000,List.of(open,finalProof,decide)));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.reviewPair(save,0,List.of(open)));
    }
}
