package com.bkanent.rag.model;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.security.http.RagEndpointPolicy;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.web.client.RestClient;

/** 启动时一次选定注册表和双模型。独立联调实例不支持在已有账本上切换或续跑。 */
public record ListingModelSwitch(RagProperties spaces, SelfHostedModels models, ListingModelCheck.Proof proof) {
    public static ListingModelSwitch select(Environment environment, RagProperties properties, DataSource dataSource,
            ObjectProvider<RagEndpointPolicy> policy, ObjectProvider<RestClient.Builder> clients) {
        var config = ListingModelPlan.read(environment);
        if (config.isEmpty()) return new ListingModelSwitch(properties, null, null);
        var plan = config.get();
        plan.validate(policy.getObject());
        // 只有显式确认同一组探测条件且隔离注册中心时，才允许候选实例启动。
        var proof = ListingModelCheck.Proof.parse(plan.pair(), environment.getProperty("RAG_LISTING_VERIFIED_PAIR"));
        if (!"N/A".equals(environment.getProperty("dubbo.registry.address"))
                || !"false".equals(environment.getProperty("spring.cloud.nacos.discovery.enabled"))) {
            throw ListingModelPlan.invalid();
        }
        var spaces = plan.isolated(properties);
        var models = new SelfHostedModels(plan, clients.getObject(), environment);
        requireEmptyLedger(dataSource);
        return new ListingModelSwitch(spaces, models, proof);
    }

    private static void requireEmptyLedger(DataSource dataSource) {
        // 旧记录按空间和文档判定完成，无法证明新向量集合已写入。只读检查，不清空或迁移任何数据。
        try (var connection = dataSource.getConnection()) {
            for (String table : new String[]{"rag_document_state", "rag_index_event"}) {
                try (var statement = connection.prepareStatement("SELECT 1 FROM " + table + " LIMIT 1")) {
                    statement.setQueryTimeout(5);
                    try (var rows = statement.executeQuery()) {
                        if (rows.next()) throw new RagException(RagErrorCode.SPACE_NOT_READY, "listingLedger");
                    }
                }
            }
        } catch (SQLException ex) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE, "listingLedger");
        }
    }
}
