package com.bkanent.business.sales.security;

import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.sales.SalesReportFacts;

/** 权威当前范围及业务事实独立校验，不直接使用报表参数授权。 */
public interface SalesReportAccess {
    SalesReportScopeReceipt authorize(String month,SalesReportScopeReceipt.Scope scope);
    SalesReportFacts.Reply read(SalesReportScopeReceipt scope);
    record RegisteredRead(SalesReportFacts.Reply facts,long expiresAtEpochSecond){}
    /** 后台只读已登记投影，不能自行选择新的人员/门店/月份。 */
    RegisteredRead readRegistered(String projectionRef,String scopeKey,String month);
}
