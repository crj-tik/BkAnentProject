package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CommissionHandoffRecipientPermissionsTest {
    @Test void independentFeeSideNeedsPersonalGrantsAndCannotStandInForSaleHistoryOrAppointments(){
        var id=HrHandoffCompletionEvidence.digest("synthetic-commission-side");
        var item=new Item(id,HrHandoffCompletionEvidence.digest("synthetic-side-version"));
        var link=HrHandoffStoreDraftJoin.commissionWitness(id);
        var family=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        var fee=new FamilyCut(family,HrHandoffStoreDraftJoin.coverage(List.of(link)),List.of(item),List.of(link));
        var allowed=Set.of("listing.commission.read.own","listing.commission.confirm.own","listing.commission.issue.own");
        assertDoesNotThrow(()->HrHandoffAuthorityConfiguration.requireRecipientOperations(null,List.of(fee),allowed::contains,false));
        for(var missing:allowed){var rest=new HashSet<>(allowed);rest.remove(missing);rest.add("listing.read.all");
            assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireRecipientOperations(null,List.of(fee),rest::contains,true));}
        // 同页另有本人预约，佣金权不替房源读取及预约操作，更不变成旧成交稿的授权。
        var appointment=new Item(HrHandoffCompletionEvidence.digest("synthetic-appointment"),id);
        var mixedItems=List.of(item,appointment).stream().sorted(Comparator.comparing(Item::opaqueRef)).toList();
        var mixed=new FamilyCut(family,HrHandoffStoreDraftJoin.coverage(List.of(link)),mixedItems,List.of(link));
        assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireRecipientOperations(null,List.of(mixed),allowed::contains,true));
        var total=new HashSet<>(allowed);total.add("listing.viewing.appointment.read.own");total.add("listing.viewing.appointment.cancel.own");
        assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireRecipientOperations(null,List.of(mixed),total::contains,false));
        assertDoesNotThrow(()->HrHandoffAuthorityConfiguration.requireRecipientOperations(null,List.of(mixed),total::contains,true));
        assertNotEquals(link,HrHandoffStoreDraftJoin.completedWitness(id));
    }
}
