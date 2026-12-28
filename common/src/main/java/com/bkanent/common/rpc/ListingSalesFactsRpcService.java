package com.bkanent.common.rpc;

import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.sales.SalesReportFacts;

/** 仅经营域持 Auth 已签短票及独立服务签名时可取本次完整事实。 */
public interface ListingSalesFactsRpcService {
    SalesReportFacts.Reply read(SalesReportScopeReceipt scope,CallerProof proof);
    SalesReportFacts.Reply refreshRegistered(String projectionRef,CallerProof proof);
}
