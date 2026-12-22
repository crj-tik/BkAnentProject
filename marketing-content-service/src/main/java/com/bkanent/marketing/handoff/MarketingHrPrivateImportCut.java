package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.ItemVersion;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅真实原店本人上传的封闭子族；不签全部素材、发布权或接手权限。 */
final class MarketingHrPrivateImportCut {
    private final JdbcTemplate jdbc;
    private final PrivateKey key;
    private final long company;
    MarketingHrPrivateImportCut(JdbcTemplate jdbc,long company,PrivateKey key) {
        this.jdbc=jdbc; this.company=company; this.key=key;
    }

    Snapshot observe(CaseSource exact,long expectedOriginalStore) {
        if (exact==null || exact.company()!=company || expectedOriginalStore<1) throw denied();
        var tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setReadOnly(true); tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); tx.setTimeout(3);
        try {
            return Objects.requireNonNull(tx.execute(status->{
                String dialect=jdbc.execute((ConnectionCallback<String>) c->c.getMetaData().getDatabaseProductName());
                if (!("H2".equals(dialect) || "MySQL".equals(dialect))) throw unavailable();
                if ("MySQL".equals(dialect) && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class)))
                    throw unavailable();
                if (!exact.equals(MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,exact.caseRef()))) throw conflict();
                var rows=jdbc.query("""
                        SELECT p.image_uuid,p.owner_user_id,p.request_hash,p.content_hash,o.company_id,o.original_store_id,o.original_author_id,
                               o.original_broker_id,o.submitted_digest,o.sanitized_digest,o.ingress_digest,o.signed_scope_digest,
                               CASE WHEN EXISTS(SELECT 1 FROM marketing_draft_image_success s WHERE s.image_uuid=p.image_uuid)
                                      OR EXISTS(SELECT 1 FROM marketing_draft_image_publication s WHERE s.image_uuid=p.image_uuid)
                                      OR EXISTS(SELECT 1 FROM marketing_root_derivative_draft d WHERE d.image_uuid=p.image_uuid)
                                    THEN 1 ELSE 0 END
                         FROM marketing_private_image_import p LEFT JOIN marketing_hr_private_import_origin o ON o.image_uuid=p.image_uuid
                         WHERE p.owner_user_id=? OR o.original_author_id=? ORDER BY p.image_uuid LIMIT 33
                        """,(r,n)->new Raw(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),
                        r.getLong(7),r.getLong(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12),r.getBoolean(13)),
                        exact.outgoing(),exact.outgoing());
                // 旧图、越店混杂、权限事实矛盾和没有原件都不是已证空；不按店先过滤掉未知。
                if (rows.isEmpty() || rows.size()>32) return Snapshot.unknown();
                var items=new java.util.ArrayList<ItemVersion>();
                for(var r:rows) {
                    if (r.author()!=exact.outgoing() || r.originalAuthor()!=exact.outgoing() || r.company()!=company
                            || r.store()!=expectedOriginalStore || r.broker()<1 || r.conflictingImage() || !hash(r.submitted()) || !hash(r.sanitized())
                            || !r.submitted().equals(r.observedSubmitted()) || !r.sanitized().equals(r.observedSanitized())
                            || !hash(r.ingress()) || !hash(r.scope())) return Snapshot.unknown();
                    if(r.id()==null || !r.id().matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) return Snapshot.unknown();
                    var alias=commit("bkanent:marketing:hr-private-import-alias:v1",String.join("\n",exact.caseRef().toString(),
                            exact.registeredDigest(),Long.toString(company),Long.toString(exact.outgoing()),Long.toString(exact.receiver()),r.id()));
                    items.add(new ItemVersion(alias,commit("bkanent:marketing:hr-private-import-version:v1",String.join("\n",alias,
                            Long.toString(r.store()),Long.toString(r.broker()),r.sanitized(),r.ingress(),r.scope()))));
                }
                items.sort(Comparator.comparing(ItemVersion::opaqueRef));
                return new Snapshot(expectedOriginalStore,List.copyOf(items));
            }));
        } catch (DataAccessException | TransactionException unreadable) { throw unavailable(); }
    }
    private String commit(String purpose,String value) {
        return AuthzCanonicalHash.bodyHash(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,value.getBytes(StandardCharsets.US_ASCII),key));
    }
    private static boolean hash(String s) { return s!=null && s.matches("[a-f0-9]{64}"); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    record Snapshot(Long originalStore,List<ItemVersion> items) {
        static Snapshot unknown() { return new Snapshot(null,List.of()); }
    }
    private record Raw(String id,long author,String submitted,String sanitized,long company,long store,long originalAuthor,long broker,
                       String observedSubmitted,String observedSanitized,String ingress,String scope,boolean conflictingImage) { }
}
