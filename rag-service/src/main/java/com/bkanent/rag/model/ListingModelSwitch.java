package com.bkanent.rag.model;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.index.ListingRecovery;
import com.bkanent.rag.index.ListingRestartAudit;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;
import com.bkanent.rag.security.http.RagEndpointPolicy;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.web.client.RestClient;

/** 启动时一次选定注册表和双模型。独立恢复实例不接流量，正常续跑必须通过全量复核。 */
public record ListingModelSwitch(RagProperties spaces, SelfHostedModels models, ListingModelCheck.Proof proof,
        String binding, boolean resume, ListingRecovery recovery) {
    public static ListingModelSwitch select(Environment environment, RagProperties properties, DataSource dataSource,
            ObjectProvider<RagEndpointPolicy> policy, ObjectProvider<RestClient.Builder> clients,
            ObjectProvider<ElasticsearchProjectionStore> keyword, ObjectProvider<SpringAiMilvusDocumentStore> vector,
            java.time.Clock clock) {
        var config = ListingModelPlan.read(environment);
        if (config.isEmpty()) return new ListingModelSwitch(properties, null, null, null, false, null);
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
        boolean resume = "resume".equals(plan.ledgerMode());
        boolean recover = "recover".equals(plan.ledgerMode());
        if (recover && environment.getProperty("rag.index.worker.enabled", Boolean.class, false)) {
            throw ListingModelPlan.invalid();
        }
        if (!resume && !recover) requireEmptyLedger(dataSource);
        var space = spaces.spaces().get("listing.knowledge");
        // 绑定两轮数值证据、双模型、命名空间和物理结构。密钥轮换及启动模式不影响复用。
        var v = space.vectorSchema();
        String binding = ListingModelPlan.hash(String.join("\n", "listing-ledger-v1", proof.token(), space.spaceId(),
                space.ownerDomain(), space.policyVersion(), space.schemaVersion(), space.elasticsearchIndex(),
                v.database(), v.collection(), v.idField(), v.contentField(), v.metadataField(), v.vectorField(),
                v.sourceTypeField(), v.sourceIdField(), v.metricType(), v.indexType(), v.indexParameters()));
        var recovery = recover ? new ListingRecovery(new ListingRestartAudit(dataSource, space, binding),
                keyword::getObject, vector::getObject, clock) : null;
        return new ListingModelSwitch(spaces, models, proof, binding, resume, recovery);
    }

    public boolean fresh() { return models != null && !resume && recovery == null; }

    private static void requireEmptyLedger(DataSource dataSource) {
        // 旧记录按空间和文档判定完成，无法证明新向量集合已写入。只读检查，不清空或迁移任何数据。
        try (var connection = dataSource.getConnection()) {
            try (var schema = connection.prepareStatement(
                    "SELECT listing_binding_sha256,listing_vector_sha256 FROM rag_document_state WHERE 1=0")) {
                schema.setQueryTimeout(5);
                schema.executeQuery().close();
            }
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
