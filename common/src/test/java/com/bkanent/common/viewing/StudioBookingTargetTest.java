package com.bkanent.common.viewing;
import com.bkanent.common.authz.StudioScopedAction.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 预约来源、时间、版本及工作执行是不同的边界，不能以读到房源代替预约承诺。 */
class StudioBookingTargetTest{
    @Test void strictIdentityAndExplicitTime(){
        for(String bad:new String[]{"FORMAL:01:39:1000","FORMAL:11:039:1000","FORMAL:11:39:0","TEMPORARY:11:39:1000","FORMAL:11:39","FORMAL:11:39:1000:1"})
            assertThrows(IllegalArgumentException.class,()->StudioBookingTarget.parse(bad,5L));
        assertThrows(IllegalArgumentException.class,()->StudioBookingTarget.parse("FORMAL:11:39:1000",null));}
    @Test void exactScopeIdempotencyAndOriginalReceipt(){
        var t=StudioBookingTarget.parse("FORMAL:11:39:1000",5L);
        var c=new Command("rk","wk","rn","ss",t.action(),t.id(),t.listingVersion(),t.payloadHash(),"0".repeat(64));t.require(c);
        assertEquals(t.businessKey(c),t.businessKey(new Command("retry","wk","rn","ss",t.action(),t.id(),5,t.payloadHash(),"1".repeat(64))));
        assertNotEquals(t.businessKey(c),t.businessKey(new Command("rk","wk","newrun","ss",t.action(),t.id(),5,t.payloadHash(),"0".repeat(64))));
        String id="8f9ea463-8334-420d-91d5-b5a13e097ee7";assertEquals("FORMAL:11:"+id,t.receiptId(id));
        assertThrows(IllegalArgumentException.class,()->StudioBookingTarget.parse(t.id(),6L).require(c));
        assertThrows(IllegalArgumentException.class,()->StudioBookingTarget.parse("FORMAL:11:39:1001",5L).require(c));}
}
