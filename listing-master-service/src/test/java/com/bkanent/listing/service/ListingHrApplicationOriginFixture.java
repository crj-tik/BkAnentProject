package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import java.nio.file.*;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** 本域真实源复用现成签名 HTTP；不签权/不搬房源。 */
public final class ListingHrApplicationOriginFixture {
    public static void attach(JdbcTemplate jdbc,ListingApplicationService app) throws Exception {
        for(String name:java.util.List.of("../sql/migrations/20261215_listing_registration_store_origin.sql",
                      "../scripts/verification/fixtures/listing-hr-application-origin.sql")){
            var ddl=Files.readString(Path.of(name)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
               .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","");
            for(String sql:ddl.split(";\\s*\\n"))if(!sql.isBlank())jdbc.execute(sql);
        }
        app.bindHrOriginal(new ListingHrApplicationOrigin(jdbc,100));
    }
    public static String observe(JdbcTemplate jdbc,long listing,String app,long store) {
        var t=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.fromString("40000000-0000-4000-8000-000000000000"),
                     100,123,124,"1".repeat(64)),store,1,"2".repeat(64));
        return new ListingHrApplicationOrigin(jdbc,100).source(t,listing,UUID.fromString(app));
    }
}
