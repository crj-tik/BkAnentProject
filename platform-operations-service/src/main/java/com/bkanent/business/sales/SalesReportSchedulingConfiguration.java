package com.bkanent.business.sales;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 只有真实经营报告能力启用时启动其有限经营事件收件及待办消费。 */
@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(prefix="platform-operations.sales",name="enabled",havingValue="true")
public class SalesReportSchedulingConfiguration {}
