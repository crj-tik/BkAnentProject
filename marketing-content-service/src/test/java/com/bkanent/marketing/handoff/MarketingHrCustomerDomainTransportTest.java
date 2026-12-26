package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MarketingHrCustomerDomainTransportTest{
    @Test void onlyActualTransportFailureMapsUnavailableAndNeverRetries(){
        for(int code:new int[]{RpcException.TIMEOUT_EXCEPTION,RpcException.NETWORK_EXCEPTION,RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER}){
            var calls=new java.util.concurrent.atomic.AtomicInteger();
            var failure=assertThrows(AuthzException.class,()->MarketingHrCustomerDomainBinding.readTransport(()->{
                calls.incrementAndGet();throw new RpcException(code);
            }));
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,failure.code());assertEquals(1,calls.get());
        }
        var denied=new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        assertSame(denied,assertThrows(AuthzException.class,()->MarketingHrCustomerDomainBinding.readTransport(()->{throw denied;})));
        var unexpected=new RpcException(RpcException.FORBIDDEN_EXCEPTION);
        assertSame(unexpected,assertThrows(RpcException.class,()->MarketingHrCustomerDomainBinding.readTransport(()->{throw unexpected;})));
        assertEquals("actual",MarketingHrCustomerDomainBinding.readTransport(()->"actual"));
    }
}
