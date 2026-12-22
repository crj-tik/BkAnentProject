package com.bkanent.listing.service;

import com.bkanent.common.authz.HandoffIsolatedAdminSupport;
import com.bkanent.common.authz.HrHandoffIngress;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,"handoff.hr-rehearsal.listing-temporary-origin-enabled"},havingValue="true")
class ListingHrTemporaryOriginConfiguration {
    @Bean ListingHrTemporaryAppointmentOrigin listingHrTemporaryAppointmentOrigin(JdbcTemplate jdbc,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new ListingHrTemporaryAppointmentOrigin(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
    }
}
