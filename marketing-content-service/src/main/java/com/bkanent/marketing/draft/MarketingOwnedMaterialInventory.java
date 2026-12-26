package com.bkanent.marketing.draft;

import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 三类本人素材账源的内部读取；调用者必须先验证本人或确切交接指派。 */
public final class MarketingOwnedMaterialInventory {
    private static final String REF = "(?:DERIVATIVE|EXTERNAL_UPLOAD|ORIGINAL):[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final String SHA = "[a-f0-9]{64}";
    private static final String SOURCE = """
            SELECT inventory_ref,image_uuid,asset_kind,head_version,head_hash,published_version,published_hash,
                   share_scope,scope_id,lineage_uuid,lineage_version,lineage_hash,grant_ref,inconsistent
            FROM (
                SELECT CONCAT('ORIGINAL:',s.image_uuid) AS inventory_ref,s.image_uuid,'ORIGINAL' AS asset_kind,
                       COALESCE(e.image_revision,s.image_revision) AS head_version,
                       COALESCE(e.image_hash,s.image_hash) AS head_hash,
                       p.image_revision AS published_version,p.image_hash AS published_hash,
                       COALESCE(sh.share_scope,'OWNER') AS share_scope,sh.scope_id,
                       NULL AS lineage_uuid,NULL AS lineage_version,NULL AS lineage_hash,NULL AS grant_ref,
                       CASE WHEN p.owner_user_id IS NOT NULL AND p.owner_user_id<>b.owner_user_id THEN 1 ELSE 0 END AS inconsistent
                FROM marketing_draft_image_success s
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                LEFT JOIN marketing_draft_image_edit e ON e.image_uuid=s.image_uuid AND e.image_revision=(
                    SELECT MAX(x.image_revision) FROM marketing_draft_image_edit x WHERE x.image_uuid=s.image_uuid)
                LEFT JOIN marketing_draft_image_publication p ON p.image_uuid=s.image_uuid
                LEFT JOIN marketing_draft_image_share sh ON sh.image_uuid=p.image_uuid
                WHERE b.owner_user_id=? AND s.image_revision=1%s
                UNION ALL
                SELECT CONCAT('DERIVATIVE:',d.image_uuid),d.image_uuid,'DERIVATIVE',
                       COALESCE(e.image_revision,1),COALESCE(e.content_hash,d.content_hash),
                       CASE WHEN p.image_uuid IS NOT NULL THEN 1 END,p.content_hash,'OWNER',NULL,
                       d.source_uuid,d.source_revision,d.source_hash,d.direct_grant_id,
                       CASE WHEN p.image_uuid IS NOT NULL AND p.content_hash<>d.content_hash THEN 1 ELSE 0 END
            """ + RootDerivativeDraftService.OWNED_DERIVATIVES + """
                %s
                UNION ALL
                SELECT CONCAT('EXTERNAL_UPLOAD:',u.image_uuid),u.image_uuid,'EXTERNAL_UPLOAD',
                       1,u.content_hash,NULL,NULL,'OWNER',NULL,NULL,NULL,NULL,NULL,0
                FROM marketing_private_image_import u WHERE u.owner_user_id=?%s
            ) owned
            """;

    private static final String WINDOW = SOURCE.formatted("", "", "") + " WHERE inventory_ref>? ORDER BY inventory_ref LIMIT ?";
    private static final String EXACT = SOURCE.formatted(" AND s.image_uuid=?", " AND d.image_uuid=?", " AND u.image_uuid=?")
            + " LIMIT 2";

    private MarketingOwnedMaterialInventory() { }

    public static boolean validRef(String value) {
        return value != null && value.matches(REF);
    }

    public static List<Entry> read(JdbcTemplate jdbc, long owner, String after, int limit) {
        if (owner < 1 || after != null && !validRef(after) || limit < 1 || limit > 501) {
            throw new IllegalArgumentException("不合法的素材盘点窗口");
        }
        return List.copyOf(jdbc.query(WINDOW, ENTRY,
                owner, owner, owner, after == null ? "" : after, limit));
    }

    /** 正式交接同一串行快照内盘点全量；普通素材列表的原技术游标不变。 */
    public static List<Entry> readForHr(JdbcTemplate jdbc,long owner) {
        if(owner<1||!TransactionSynchronizationManager.isActualTransactionActive()
                ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE)
                    .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())) {
            throw new IllegalArgumentException("正式交接盘点要求同一串行事务");
        }
        return List.copyOf(com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,
                SOURCE.formatted("", "", "")+" ORDER BY inventory_ref /* HR_PAGE */",ENTRY,owner,owner,owner));
    }

    public static List<Entry> readExact(JdbcTemplate jdbc,long owner,UUID image) {
        if(owner<1||image==null)throw new IllegalArgumentException("不合法的确切素材");
        String id=image.toString();
        return List.copyOf(jdbc.query(EXACT,ENTRY,owner,id,owner,id,owner,id));
    }

    public static List<Entry> lockPrivateReceiptCandidates(JdbcTemplate jdbc, long owner, Entry frozen) {
        if (owner < 1 || frozen == null || !frozen.privateForReceipt()
                || !TransactionSynchronizationManager.isActualTransactionActive()
                || !Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE)
                    .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())) {
            throw new IllegalArgumentException("素材签收只允许在受管串行事务中复核");
        }
        var id = frozen.id().toString();
        // 锁定实际作者的原始行，与原图改版及衍生出版的写入互斥；不读取图片字节。
        var sql = switch (frozen.kind()) {
            case "ORIGINAL" -> """
                    SELECT s.image_uuid FROM marketing_draft_image_success s
                    JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                    WHERE s.image_uuid=? AND b.owner_user_id=? AND s.image_revision=1 FOR UPDATE
                    """;
            case "DERIVATIVE" -> """
                    SELECT image_uuid FROM marketing_root_derivative_draft WHERE image_uuid=? AND creator_id=? FOR UPDATE
                    """;
            case "EXTERNAL_UPLOAD" -> """
                    SELECT image_uuid FROM marketing_private_image_import WHERE image_uuid=? AND owner_user_id=? FOR UPDATE
                    """;
            default -> throw new IllegalArgumentException("未知素材类别");
        };
        if (jdbc.queryForList(sql, String.class, id, owner).size() != 1) return List.of();
        // 同一 UUID 如落入多个本人账源，不借一个类别的许可签另一个。
        return List.copyOf(jdbc.query(EXACT, ENTRY, owner, id, owner, id, owner, id));
    }

    private static final RowMapper<Entry> ENTRY = (rs, row) -> {
        // 归属或冻结出版记录对不上时不能删掉该行并假装盘点完整。
        if (rs.getBoolean(14)) throw new DataRetrievalFailureException("素材归属或出版记录不一致");
        try {
            var lineageId = rs.getString(10);
            var lineage = lineageId == null ? null :
                    new Lineage(UUID.fromString(lineageId), new Version(rs.getLong(11), rs.getString(12)), rs.getString(13));
            var published = rs.getObject(6, Long.class);
            return new Entry(rs.getString(1), UUID.fromString(rs.getString(2)), rs.getString(3),
                    new Version(rs.getLong(4), rs.getString(5)),
                    published == null ? null : new Version(published, rs.getString(7)),
                    rs.getString(8), rs.getObject(9, Long.class), lineage);
        } catch (IllegalArgumentException malformed) {
            throw new DataRetrievalFailureException("实际素材引用不合法", malformed);
        }
    };

    public record Version(long version, String hash) {
        public Version {
            if (version < 1 || hash == null || !hash.matches(SHA)) throw new IllegalArgumentException("不合法的图版");
        }
    }

    public record Lineage(UUID directSource, Version sourceVersion, String grant) {
        public Lineage {
            if (directSource == null || sourceVersion == null || grant == null || grant.isBlank() || grant.length() > 36) {
                throw new IllegalArgumentException("缺少确切的衍生来源");
            }
        }
    }

    public record Entry(String ref, UUID id, String kind, Version head, Version published,
                        String scope, Long organization, Lineage lineage) {
        public boolean privateForReceipt() {
            return published == null && "OWNER".equals(scope);
        }

        public Entry {
            if (!validRef(ref) || id == null || !ref.equals(kind + ":" + id) || head == null
                    || ("DERIVATIVE".equals(kind) != (lineage != null))
                    || published != null && published.version() > head.version()
                    || "EXTERNAL_UPLOAD".equals(kind) && (head.version() != 1 || published != null)
                    || !"ORIGINAL".equals(kind) && !"OWNER".equals(scope)
                    || ("OWNER".equals(scope) ? organization != null
                      : (!("STORE".equals(scope) || "COMPANY".equals(scope)) || organization == null
                         || organization < 1 || published == null))) {
                throw new IllegalArgumentException("素材范围或版本不一致");
            }
        }
    }
}
