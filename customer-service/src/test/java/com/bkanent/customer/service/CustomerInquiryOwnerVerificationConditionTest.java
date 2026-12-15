package com.bkanent.customer.service;

import com.bkanent.customer.controller.CustomerInquiryVerificationV1Controller;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CustomerInquiryOwnerVerificationConditionTest {
    @Test
    void ownerVerificationIsNotRegisteredByDefault() {
        var runner=new ApplicationContextRunner()
                .withBean(JdbcTemplate.class,()->mock(JdbcTemplate.class))
                .withBean(ListingInquiryVerifyClient.class,()->mock(ListingInquiryVerifyClient.class))
                .withBean(PlatformTransactionManager.class,()->mock(PlatformTransactionManager.class))
                .withUserConfiguration(CustomerInquiryOwnerVerification.class,CustomerInquiryVerificationV1Controller.class);
        runner.run(context->assertThat(context).doesNotHaveBean(CustomerInquiryVerificationV1Controller.class));
        runner.withPropertyValues("customer.inquiry-verification-v1.enabled=true")
                .run(context->assertThat(context).hasSingleBean(CustomerInquiryVerificationV1Controller.class));
    }
}
