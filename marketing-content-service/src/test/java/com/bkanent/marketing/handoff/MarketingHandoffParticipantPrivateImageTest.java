package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.MarketingHandoffFirstView;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.Entry;
import com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.Version;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MarketingHandoffParticipantPrivateImageTest {
    private static final String HASH = "a".repeat(64);
    private static final String ANCHOR = "b".repeat(64);
    private static final UUID CASE = UUID.fromString("273e9ecc-f226-4104-85a8-efaac71b8fa0");
    private static final UUID EVENT = UUID.fromString("3293ed23-93b5-4f35-8078-cf6fd999b0d3");
    private static final UUID FIRST = UUID.fromString("d6354781-e008-44fb-8f0e-6f563aeef833");
    private static final UUID SECOND = UUID.fromString("eb43e7e1-e4e6-45d8-9ecf-75b7a80b2e13");
    private static final Version V1 = new Version(1,HASH);

    @Test void onlyExactPreMoveImportedMaterialHasOneStableOpaqueItem() {
        var snapshot=snapshot(imported(FIRST),imported(SECOND),original(EVENT,true));
        var valid=MarketingHandoffParticipantCut.privateFirstView(scope(CASE,1),snapshot,Map.of(FIRST,HASH));
        assertEquals(1,valid.size());
        assertEquals(valid,MarketingHandoffParticipantCut.privateFirstView(scope(CASE,1),snapshot,Map.of(FIRST,HASH)));
        assertNotEquals(valid,MarketingHandoffParticipantCut.privateFirstView(scope(CASE,2),snapshot,Map.of(FIRST,HASH)));
        assertNotEquals(valid,MarketingHandoffParticipantCut.privateFirstView(scope(SECOND,1),snapshot,Map.of(FIRST,HASH)));
        assertFalse(valid.get(0).toString().contains(FIRST.toString()));
        assertNotEquals(HASH,valid.get(0).versionDigest());
        assertTrue(MarketingHandoffParticipantCut.privateFirstView(scope(CASE,1),snapshot,Map.of()).isEmpty());
    }

    @Test void noCoverageClaimWhenArchiveIsMissingWrongVersionOrConflictingCategory() {
        assertThrows(AuthzException.class,()->MarketingHandoffParticipantCut.privateFirstView(
                scope(CASE,1),snapshot(imported(SECOND)),Map.of(FIRST,HASH)));
        assertThrows(AuthzException.class,()->MarketingHandoffParticipantCut.privateFirstView(
                scope(CASE,1),snapshot(imported(FIRST)),Map.of(FIRST,ANCHOR)));
        assertThrows(AuthzException.class,()->MarketingHandoffParticipantCut.privateFirstView(
                scope(CASE,1),snapshot(imported(FIRST),original(FIRST,false)),Map.of(FIRST,HASH)));
        assertThrows(AuthzException.class,()->MarketingHandoffParticipantCut.privateFirstView(
                scope(CASE,1),snapshot(original(FIRST,true)),Map.of(FIRST,HASH)));
    }

    private static MarketingHandoffFirstView.Scope scope(UUID ref,long version) {
        return new MarketingHandoffFirstView.Scope(ref,EVENT,50,103,105,109,109,881,1881,155,1,81,1,1,version,ANCHOR,HASH);
    }
    private static Entry imported(UUID id) {
        return new Entry("EXTERNAL_UPLOAD:"+id,id,"EXTERNAL_UPLOAD",V1,null,"OWNER",null,null);
    }
    private static Entry original(UUID id,boolean shared) {
        return new Entry("ORIGINAL:"+id,id,"ORIGINAL",V1,shared?V1:null,shared?"STORE":"OWNER",shared?881L:null,null);
    }
    private static MarketingHandoffJointArchive.Snapshot snapshot(Entry... entries) {
        return new MarketingHandoffJointArchive.Snapshot(new MarketingHandoffJointArchive.Ref(CASE,81,1),
                Instant.EPOCH,HASH,new MarketingHandoffJointArchive.Payload("PARTIAL_V1",List.of(entries),
                    List.of(),List.of(),List.of(),List.of(),List.of(),List.of(),List.of(),List.of(),List.of()));
    }
}
