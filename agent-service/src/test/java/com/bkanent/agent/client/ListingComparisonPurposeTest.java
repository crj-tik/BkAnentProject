package com.bkanent.agent.client;
import com.bkanent.common.agent.SkillSelection;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ListingComparisonPurposeTest {
    private final SkillSelection comparison=new SkillSelection("listing-comparison","1.0");
    private final Map<String,Object> one=Map.of("sourceSystem","legacy-local","sourceId","21","revision","v5","contentHash","a".repeat(64));
    private final Map<String,Object> two=Map.of("listingRef",Map.of("sourceSystem","legacy-local","sourceId","22"),"expectedRevision","v5");
    @Test void exactExistingStructuresChooseSeparateOperations(){
        assertThat(ListingComparisonPurpose.operation(comparison,Map.of("listingRefs",List.of(one,two)))).isEqualTo("compare.report.create");
        assertThat(ListingComparisonPurpose.operation(comparison,Map.of("comparisonPurpose","CREATE","listingRefs",List.of(one,two)))).isEqualTo("compare.report.create");
        assertThat(ListingComparisonPurpose.operation(comparison,Map.of("reportId","a".repeat(32)))).isEqualTo("compare.report.read.own");
        assertThat(ListingComparisonPurpose.operation(comparison,Map.of("comparisonPurpose","READ","reportId","previous.report-1"))).isEqualTo("compare.report.read.own");
        assertThat(ListingComparisonPurpose.operation(new SkillSelection("listing-search",null),Map.of("reportId","p"))).isNull();
    }
    @Test void missingMixedOrContradictoryPurposeNeverUpgradesPrivileges(){
        for(var bad:List.<Map<String,Object>>of(Map.of(),Map.of("reportId","old","listingRefs",List.of(one,two)),
                Map.of("comparisonPurpose","CREATE","reportId","old"),Map.of("comparisonPurpose","READ","listingRefs",List.of(one,two)),
                Map.of("reportId","../../private"),Map.of("listingRefs",List.of(one,one)),
                Map.of("listingRefs",List.of(one,Map.of("listingRef","bad","sourceSystem","legacy-local","sourceId","22","revision","v5"))),
                Map.of("listingRefs",List.of(one,Map.of("sourceSystem","legacy-local","sourceId","22","revision","v4","expectedRevision","v5"))),
                Map.of("listingRefs",List.of(one,Map.of("listingRef",Map.of("sourceSystem","legacy-local","sourceId","22")))))){
            assertThat(assertThrows(AuthzException.class,()->ListingComparisonPurpose.operation(comparison,bad)).code()).isEqualTo(AuthzErrorCode.INVALID_ARGUMENT);
        }
    }
}
