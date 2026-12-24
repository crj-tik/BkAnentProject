package com.bkanent.auth.authorization;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class BrokerMobileTest {
    @Test void equivalentLocalAndInternationalShapeAndReservedSyntheticNumbers() {
        assertEquals(BrokerMobile.normalize("13800000000"),BrokerMobile.normalize("+86 138-0000-0000"));
        assertEquals("+12025550147",BrokerMobile.normalize("+1 (202) 555-0147"));
        for(String invalid:new String[]{"","123456","+86 01234567890","008613800000000","+12025550147x12"})
            assertThrows(ResponseStatusException.class,()->BrokerMobile.normalize(invalid));
    }
}
