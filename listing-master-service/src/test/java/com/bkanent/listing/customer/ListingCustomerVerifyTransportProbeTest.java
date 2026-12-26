package com.bkanent.listing.customer;

import org.apache.dubbo.rpc.service.EchoService;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ListingCustomerVerifyTransportProbeTest{
    @Test void sameActualEchoMustReturnExactFreshTransportChallenge(){
        var seen=new java.util.ArrayList<Object>();
        EchoService echo=challenge->{seen.add(challenge);return challenge;};
        ListingCustomerVerifyTransportProbe.requireEcho(echo);
        ListingCustomerVerifyTransportProbe.requireEcho(echo);
        assertEquals(2,seen.size());assertNotEquals(seen.get(0),seen.get(1));
        assertThrows(IllegalStateException.class,()->ListingCustomerVerifyTransportProbe.requireEcho((EchoService)unused->"stale"));
        assertThrows(IllegalStateException.class,()->ListingCustomerVerifyTransportProbe.requireEcho(new Object()));
    }
}
