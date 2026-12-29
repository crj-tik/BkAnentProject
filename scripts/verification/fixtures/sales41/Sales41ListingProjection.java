package com.bkanent.listing.rag;

import com.bkanent.listing.service.Sales41ListingProjectionStore;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.bkanent.auth.authorization.SalesRateAuthFixture.KEY_ID;

/** 仅真实报表登记表接入原签约/过户/佣金/退款Flow，不创建、不重写第二份成交事实。 */
public final class Sales41ListingProjection extends Sales41ListingProjectionStore {
    public Sales41ListingProjection(SalesRateComposedAcceptance.Flow flow)throws Exception{
        super(prepare(flow),flow.base.tx.getTransactionManager(),flow.terms,KEY_ID,flow.fx.authority,flow.fx.reportKey);
    }
    private static JdbcTemplate prepare(SalesRateComposedAcceptance.Flow flow)throws Exception{
        flow.install("20261228_listing_sales_report_projection");
        return flow.j;
    }
}
