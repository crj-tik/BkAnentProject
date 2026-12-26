package com.bkanent.customer.service.impl;

import com.bkanent.common.listing.*;
import com.bkanent.common.rag.RagException;
import com.bkanent.customer.a2a.CustomerMatchingCandidateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CustomerMatchingSoftRankTest {
    private final ObjectMapper json=new ObjectMapper();
    @Test void allVerifiedCandidatesRankBeforeContractLimitAndRejectHardMismatch(){
        var c=json.createObjectNode().put("budgetUpperYuan","3000000").put("preferredLayout","三房两厅");
        c.putArray("regionRefs").add("440106");c.putObject("exactLayout").put("bedrooms",3);
        c.putObject("preferredArea").put("minimumSquareMetres","100").put("maximumSquareMetres","150");
        var actual=new ArrayList<CustomerMatchingCandidateService.Candidate>();
        // 放宽项先到，特别是第十二套才出现完整偏好；不能先按搜索顺序截断。
        for(int i=1;i<=11;i++)actual.add(make(i,"440106","2500000","三房两厅",i==3?null:"80",c));
        actual.add(make(12,"440106","2500000","3室2厅","130",c));
        var prepared=CustomerMatchingCandidateService.rank(actual,c);
        assertEquals(12,prepared.candidates().size());assertEquals(10,prepared.ranked().size());
        var first=prepared.ranked().get(0).item(json);
        assertEquals("12",first.at("/listingRef/sourceId").textValue());assertEquals("EXACT_PREFERENCES",first.path("matchTier").textValue());
        assertFalse(first.has("matchScore"));assertTrue(first.path("preferenceDifferences").isEmpty());
        assertTrue(prepared.ranked().subList(1,10).stream().allMatch(r->!r.evaluation().exact()&&r.score()==null));
        for(var bad:List.of(make(21,"440106","3100000","三房两厅","130",c),
                make(22,"440105","2500000","三房两厅","130",c),
                make(23,"440106","2500000","两房两厅","130",c)))
            assertThrows(RagException.class,()->CustomerMatchingCandidateService.rank(List.of(bad),c));
        var result=json.createObjectNode().put("outcome","MATCHED");
        var matches=result.putArray("matches");prepared.ranked().forEach(r->matches.add(r.item(json)));
        assertDoesNotThrow(()->prepared.requireCompleted(json,result));
        var reordered=result.deepCopy();var a=reordered.withArray("matches");var moved=a.remove(0);a.add(moved);
        assertThrows(RagException.class,()->prepared.requireCompleted(json,reordered));
        var omitted=result.deepCopy();omitted.withArray("matches").remove(9);
        assertThrows(RagException.class,()->prepared.requireCompleted(json,omitted));
    }
    private CustomerMatchingCandidateService.Candidate make(long id,String region,String price,String layout,String area,com.fasterxml.jackson.databind.JsonNode c){
        var snapshot=ListingSnapshotFactory.create(new ListingRef("legacy-local",Long.toString(id)),"listing-v3",Instant.now(),ListingDataMode.UNKNOWN,
                "legacy-local",new ListingSnapshotFacts("合成",area,new ListingMoney(price,"CNY",ListingMoney.Unit.YUAN),
                Map.of("districtCode",region,"layout",layout,"status","ON_SALE"),List.of()));
        return CustomerMatchingCandidateService.candidate(snapshot,c);
    }
}
