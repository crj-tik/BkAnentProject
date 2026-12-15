package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.workflow.MarketingSaveLineage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

/** 供已完成范围验证的内部调用方读确切稿版证据，不注册查询接口。 */
public final class MarketingSaveLineageReader {
    private static final String EVIDENCE = """
            SELECT p.task_id,p.request_id,p.run_id,p.continuation_id,p.result_message_id,p.content_id,p.revision_no,p.content_hash,
            d.current_revision,r.content_hash AS stored_hash,x.result_json AS saved_result
            FROM marketing_workflow_draft_save_lineage p
            JOIN marketing_workflow_draft_task t ON t.task_id=p.task_id AND t.owner_user_id=p.owner_user_id
                AND t.run_id=p.run_id AND t.action_name='marketing.draft.save'
            LEFT JOIN marketing_workflow_draft_receipt x ON x.task_id=p.task_id AND x.request_message_id=p.continuation_id
            LEFT JOIN marketing_workflow_draft d ON d.content_id=p.content_id AND d.owner_user_id=p.owner_user_id
            LEFT JOIN marketing_workflow_draft_revision r ON r.content_id=d.content_id AND r.revision_no=p.revision_no
            """;

    private MarketingSaveLineageReader() { }

    // 内部按完全限定的原范围只读，不注册入口；旧任务或作用域不符不会回填或被猜为完成。
    public static java.util.Optional<MarketingSaveLineage.MarketingSave> read(JdbcTemplate jdbc,
            ObjectMapper mapper, MarketingSaveLineage.Origin expected) {
        return jdbc.query(EVIDENCE + """
                WHERE p.task_id=? AND p.run_id=? AND p.request_id=? AND p.owner_user_id=? AND p.company_id=? AND p.department_id=?
                """, (rs, row) -> evidence(mapper, expected, rs), expected.rootMessage(), expected.run(), expected.request(), Long.parseLong(expected.actor()),
                expected.company(), expected.department()).stream().findFirst();
    }

    /** 只归档当前稿版与其受管保存回执，不含正文、源房源、账号凭证或旧组织猜补。 */
    public static java.util.List<MarketingSaveLineage.MarketingSave> readCurrentArchiveFacts(JdbcTemplate jdbc,
            ObjectMapper mapper, long owner, long company, long department, int limit) {
        // 未安装该原始账源时，已归档的其他来源仍可检查，但始终不是完整交接。
        if (!installed(jdbc)) return java.util.List.of();
        var rows = jdbc.query(EVIDENCE + """
                WHERE p.owner_user_id=? AND p.company_id=? AND p.department_id=? AND d.current_revision=p.revision_no
                ORDER BY p.content_id,p.task_id LIMIT ?
                """, (rs, n) -> evidence(mapper, new MarketingSaveLineage.Origin(Long.toString(owner), company, department,
                rs.getString("run_id"), rs.getString("request_id"), rs.getString("task_id")), rs),
                owner, company, department, limit + 1);
        if (rows.size() > limit) throw new org.springframework.dao.DataRetrievalFailureException("原稿版归档超限");
        return java.util.List.copyOf(rows);
    }

    private static boolean installed(JdbcTemplate jdbc) {
        return Boolean.TRUE.equals(jdbc.execute(
                (org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
                    var meta = connection.getMetaData();
                    String table = "marketing_workflow_draft_save_lineage";
                    String pattern = meta.storesUpperCaseIdentifiers() ? table.toUpperCase(java.util.Locale.ROOT) : table;
                    try (var tables = meta.getTables(connection.getCatalog(), connection.getSchema(), pattern, null)) {
                        while (tables.next()) if (table.equalsIgnoreCase(tables.getString("TABLE_NAME"))) return true;
                        return false;
                    }
                }));
    }

    /** 扫原经办的全部稿头后，才按已冻结原组织归类现可签收草稿；未知不会形成空库证明。 */
    public static ReceivableCoverage readReceivableCoverage(JdbcTemplate jdbc,ObjectMapper mapper,long owner,
            long company,long department,int limit) {
        if (limit<1 || limit>500 || !installed(jdbc)) return new ReceivableCoverage(true,java.util.List.of());
        var rows=jdbc.query("""
                SELECT d.content_id AS head_id,d.current_revision,d.active_review_task_id,r.content_hash AS stored_hash,
                       a.owner_user_id AS approved_owner,p.task_id,p.request_id,p.run_id,p.continuation_id,p.result_message_id,
                       p.content_id,p.revision_no,p.content_hash,p.owner_user_id,p.company_id,p.department_id,
                       t.task_id AS source_task,x.task_id AS source_receipt,
                       CASE WHEN p.company_id=? AND p.department_id=? THEN x.result_json ELSE NULL END AS saved_result
                FROM marketing_workflow_draft d
                LEFT JOIN marketing_workflow_draft_revision r ON r.content_id=d.content_id AND r.revision_no=d.current_revision
                LEFT JOIN marketing_workflow_draft_approval a ON a.content_id=d.content_id AND a.revision_no=d.current_revision
                LEFT JOIN marketing_workflow_draft_save_lineage p ON p.content_id=d.content_id AND p.revision_no=d.current_revision
                LEFT JOIN marketing_workflow_draft_task t ON t.task_id=p.task_id AND t.owner_user_id=p.owner_user_id
                      AND t.run_id=p.run_id AND t.action_name='marketing.draft.save'
                LEFT JOIN marketing_workflow_draft_receipt x ON x.task_id=p.task_id AND x.request_message_id=p.continuation_id
                WHERE d.owner_user_id=? ORDER BY d.content_id,p.task_id LIMIT ?
                """,(rs,n)->{
            var id=rs.getString("head_id");
            var stored=rs.getString("stored_hash");
            if (stored==null || !stored.matches("[a-f0-9]{64}") || rs.getLong("current_revision")<1) return new Candidate(id,true,null);
            var approval=rs.getObject("approved_owner",Long.class);
            // 真实审核或同人批准属于另一项业务，不能充当当前可签收的未送审稿。
            if (approval!=null) return new Candidate(id,approval!=owner,null);
            if (rs.getString("active_review_task_id")!=null) return new Candidate(id,false,null);
            if (rs.getString("source_task")==null || rs.getString("source_receipt")==null || rs.getLong("owner_user_id")!=owner
                    || !stored.equals(rs.getString("content_hash")) || rs.getLong("company_id")<1 || rs.getLong("department_id")<1) {
                return new Candidate(id,true,null);
            }
            if (company!=rs.getLong("company_id") || department!=rs.getLong("department_id")) return new Candidate(id,false,null);
            try {
                var origin=new MarketingSaveLineage.Origin(Long.toString(owner),company,department,rs.getString("run_id"),
                        rs.getString("request_id"),rs.getString("task_id"));
                var saved=evidence(mapper,origin,rs);
                return new Candidate(id,saved.outcome()==null || !saved.current(),saved);
            } catch (IllegalArgumentException | org.springframework.dao.DataRetrievalFailureException malformed) {
                return new Candidate(id,true,null);
            }
        },company,department,owner,limit+1);
        if (rows.size()>limit) return new ReceivableCoverage(true,java.util.List.of());
        var byHead=new java.util.LinkedHashMap<String,java.util.List<Candidate>>();
        for (var row:rows) byHead.computeIfAbsent(row.head(),ignored->new java.util.ArrayList<>()).add(row);
        boolean blocked=false;
        var proven=new java.util.ArrayList<MarketingSaveLineage.MarketingSave>();
        for (var matches:byHead.values()) {
            if (matches.size()!=1 || matches.get(0).blocked()) {
                blocked=true;
                continue;
            }
            if (matches.get(0).saved()!=null) proven.add(matches.get(0).saved());
        }
        return new ReceivableCoverage(blocked,java.util.List.copyOf(proven));
    }

    public record ReceivableCoverage(boolean blocked,java.util.List<MarketingSaveLineage.MarketingSave> proven) { }
    private record Candidate(String head,boolean blocked,MarketingSaveLineage.MarketingSave saved) { }

    public static boolean stillReceivable(JdbcTemplate jdbc, ObjectMapper mapper, MarketingSaveLineage.MarketingSave frozen,
            long owner, long company, long department, boolean lock) {
        var origin = frozen.origin();
        var item = frozen.outcome();
        if (!frozen.current() || item == null || !Long.toString(owner).equals(origin.actor())
                || company != origin.company() || department != origin.department()) return false;
        // 签收事务与送审共锁稿头；提交前只读复核也要求稿版未变、没有在审或已批准。
        var heads = jdbc.query("""
                SELECT current_revision,active_review_task_id FROM marketing_workflow_draft
                WHERE content_id=? AND owner_user_id=?
                """ + (lock ? " FOR UPDATE" : ""), (rs, n) ->
                rs.getLong(1) == item.revision() && rs.getString(2) == null, item.content(), owner);
        if (!heads.equals(java.util.List.of(true))) return false;
        if (read(jdbc, mapper, origin).filter(frozen::equals).isEmpty()) return false;
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_workflow_draft_approval WHERE content_id=? AND revision_no=?
                """, Integer.class, item.content(), item.revision()) == 0;
    }

    private static MarketingSaveLineage.MarketingSave evidence(ObjectMapper mapper, MarketingSaveLineage.Origin expected,
            java.sql.ResultSet rs) throws java.sql.SQLException {
        String continuation = rs.getString("continuation_id");
        if (continuation == null) return new MarketingSaveLineage.MarketingSave(expected, null, false);
        var saved = new MarketingSaveLineage.Saved(continuation, rs.getString("result_message_id"),
                rs.getString("content_id"), rs.getLong("revision_no"), rs.getString("content_hash"));
        var receipt = decode(mapper, rs.getString("saved_result"));
        if (!saved.hash().equals(rs.getString("stored_hash")) || receipt == null
                || !"SUCCEEDED".equals(receipt.path("status").textValue())
                || !saved.receipt().equals(receipt.path("messageId").textValue())
                || !saved.continuation().equals(receipt.path("inReplyTo").textValue())
                || !saved.content().equals(receipt.at("/payload/ref/contentId").textValue())
                || saved.revision() != receipt.at("/payload/ref/revision").longValue()
                || !saved.hash().equals(receipt.at("/payload/ref/contentHash").textValue())) {
            throw new org.springframework.dao.DataRetrievalFailureException("营销原稿版证据与账本不一致");
        }
        return new MarketingSaveLineage.MarketingSave(expected, saved, rs.getLong("current_revision") == saved.revision());
    }

    private static JsonNode decode(ObjectMapper mapper, String json) {
        if (json == null) return null;
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException malformed) {
            throw new org.springframework.dao.DataRetrievalFailureException("营销原回执不能读取");
        }
    }
}
