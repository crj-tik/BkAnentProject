package com.bkanent.listing.service;
import com.bkanent.common.authz.HandoffIsolatedAdminSupport;
import org.springframework.context.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import java.time.Clock;
@Configuration(proxyBeanMethods=false)
@Profile("refund-verification-rehearsal")
@ConditionalOnProperty(name="listing.commission.refund.verification.isolated-enabled",havingValue="true")
class ListingCommissionRefundVerificationConfiguration {
    @Bean ListingCommissionRefundVerification isolatedRefundVerification(Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new ListingCommissionRefundVerification.IsolatedSimulation(Clock.systemUTC());
    }
}
