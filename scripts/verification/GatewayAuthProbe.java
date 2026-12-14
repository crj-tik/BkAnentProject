import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.file.*;
import java.time.Instant;
import java.sql.*;
import java.util.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class GatewayAuthProbe {
    static final String RIGHTS = "marketing.campaign.rights.review";
    static final String PUBLISH = "marketing.campaign.publish";
    private static void seedSql(Connection c, Statement s, boolean migrated, String sql) throws SQLException {
        if (migrated && sql.startsWith("INSERT INTO auth_role(id,")) {
            // 受管角色保留原样。只有本轮合成角色使用测试前缀，实际权限来自显式分派。
            sql = sql.replaceAll("(\\([0-9]+,')([A-Z_]+)(')", "$1TP_$2$3");
        }
        if (migrated && sql.startsWith("INSERT INTO auth_permission(")) {
            // 重用受管权限，不更新已有权限、启用状态或版本；缺少测试动作才补最小目录记录。
            var items = java.util.regex.Pattern.compile("\\('([^']+)','([^']+)','([^']+)'\\)").matcher(sql);
            while (items.find()) {
                // 已退休的通用动作仍由签名上下文绑定，不恢复为数据库角色授权。
                if (AuthzOperationPolicy.isBaseline(items.group(1))) continue;
                try (var read = c.prepareStatement("SELECT domain,operation,active FROM auth_permission WHERE permission_code=?")) {
                    read.setString(1, items.group(1));
                    try (var row = read.executeQuery()) {
                        if (row.next()) {
                            if (!row.getBoolean(3) || !items.group(2).equals(row.getString(1))
                                    || !items.group(3).equals(row.getString(2))) throw new SQLException("受管权限定义不符: " + items.group(1));
                        } else {
                            try (var insert = c.prepareStatement("INSERT INTO auth_permission(permission_code,domain,operation) VALUES (?,?,?)")) {
                                for (int j=1; j<=3; j++) insert.setString(j, items.group(j));
                                insert.executeUpdate();
                            }
                        }
                    }
                }
            }
        } else if (migrated && sql.startsWith("INSERT INTO auth_role_permission ")) {
            var entries = java.util.regex.Pattern.compile("\\(([0-9]+),'([^']+)'\\)").matcher(sql);
            try (var insert = c.prepareStatement("INSERT INTO auth_role_permission(role_id,permission_code) VALUES (?,?)")) {
                while (entries.find()) {
                    if (AuthzOperationPolicy.isBaseline(entries.group(2))) continue;
                    insert.setLong(1, Long.parseLong(entries.group(1)));
                    insert.setString(2, entries.group(2));
                    insert.executeUpdate();
                }
            }
        } else {
            s.execute(sql);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("seed")) {
            var pass = Files.readString(Path.of(args[3])).trim();
            boolean migrated = args[1].startsWith("jdbc:mysql:");
            try (var c = DriverManager.getConnection(args[1], migrated ? "bk_sale_auth_app" : "sa",
                    migrated ? System.getenv("BK_SALE_AUTH_APP_PW") : ""); var s = c.createStatement()) {
                if (!migrated) {
                    for (String sql : Files.readString(Path.of(args[2])).split(";"))
                        if (!sql.isBlank()) s.execute(sql);
                }
                seedSql(c, s, migrated, "INSERT INTO auth_role(id,role_code,role_name) VALUES (11,'ADMIN','测试管理员'),(12,'CASE_REVIEW','案例专项审核'),(13,'BROKER','测试经纪')");
                seedSql(c, s, migrated, "INSERT INTO auth_permission(permission_code,domain,operation) VALUES ('auth.users.manage','auth','users.manage'),('auth.roles.manage','auth','roles.manage'),('"+RIGHTS+"','marketing','campaign.rights.review'),('"+PUBLISH+"','marketing','campaign.publish'),('marketing.draft.write.own','marketing','draft.write.own')");
                seedSql(c, s, migrated, "INSERT INTO auth_role_permission VALUES (11,'auth.users.manage'),(11,'auth.roles.manage'),(12,'"+RIGHTS+"'),(13,'"+PUBLISH+"'),(13,'marketing.draft.write.own')");
                try (var a = c.prepareStatement("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES (?,?,?,?,?,'rehearsal',?)")) {
                    var hash = new BCryptPasswordEncoder().encode(pass);
                    String[] users = {"pilot-admin","pilot-review","pilot-agent","pilot-other"};
                    String[] roles = {"ADMIN","CASE_REVIEW","BROKER","CASE_REVIEW"};
                    for(int i=0;i<users.length;i++){
                        a.setInt(1,101+i);a.setString(2,users[i]);a.setString(3,hash);
                        a.setString(4,users[i]);a.setString(5,roles[i]);a.setInt(6,i==0?1:0);a.executeUpdate();
                    }
                }
                seedSql(c, s, migrated, "INSERT INTO auth_user_authorization_state(user_id,status) SELECT id,'ACTIVE' FROM user_account WHERE tenant_code='rehearsal' AND id BETWEEN 101 AND 108");
                seedSql(c, s, migrated, "INSERT INTO auth_user_role(user_id,role_id) VALUES(101,11),(102,12),(103,13),(104,12)");
                seedSql(c, s, migrated, "INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES(50,'PILOT','测试公司','COMPANY',NULL),(81,'MKT','营销一部','DEPARTMENT',50),(82,'ADV','营销二部','DEPARTMENT',50)");
                seedSql(c, s, migrated, "INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(101,50,1),(102,81,1),(103,81,1),(104,82,1)");
                seedSql(c, s, migrated, "INSERT INTO auth_user_business_identity VALUES(103,'BROKER',401)");
                if (args.length == 5 && "site-loss".equals(args[4]) && !migrated) {
                    // 同门店、同发布角色、同渠道分派，仍不能读取其他发布人的失权记录。
                    seedSql(c, s, false, "INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) SELECT 105,'pilot-site-peer',password_hash,'合成同店经纪','BROKER',tenant_code,0 FROM user_account WHERE id=103");
                    seedSql(c, s, false, "INSERT INTO auth_user_authorization_state(user_id,status) VALUES(105,'ACTIVE')");
                    seedSql(c, s, false, "INSERT INTO auth_user_role(user_id,role_id) VALUES(105,13)");
                    seedSql(c, s, false, "INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(105,81,1)");
                    seedSql(c, s, false, "INSERT INTO auth_user_business_identity VALUES(105,'BROKER',403)");
                }
                if (args.length >= 5 && Set.of("listing-source", "listing-source-case").contains(args[4])) {
                    // 只扩展本轮合成角色，不影响原营销授权探针。
                    seedSql(c, s, migrated, "INSERT INTO auth_user_business_identity VALUES(104,'BROKER',402)");
                    seedSql(c, s, migrated, "INSERT INTO auth_permission(permission_code,domain,operation) VALUES ('customer.read','customer','read'),('listing.read','listing','read'),('listing.create','listing','create'),('listing.update.own','listing','update.own'),('listing.status.update.own','listing','status.update.own'),('listing.application.review','listing','application.review')");
                    seedSql(c, s, migrated, "INSERT INTO auth_role_permission VALUES (13,'customer.read'),(13,'listing.read'),(13,'listing.create'),(13,'listing.update.own'),(13,'listing.status.update.own'),(12,'listing.application.review')");
                    seedSql(c, s, migrated, "INSERT INTO auth_role(id,role_code,role_name) VALUES(14,'FOREIGN_PILOT','其他公司测试')");
                    seedSql(c, s, migrated, "INSERT INTO auth_role_permission VALUES(14,'listing.read'),(14,'marketing.draft.write.own'),(14,'listing.application.review')");
                    seedSql(c, s, migrated, "UPDATE auth_user_role SET role_id=14 WHERE user_id=104");
                    seedSql(c, s, migrated, "INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES(51,'FOREIGN','其他测试公司','COMPANY',NULL),(83,'FOREIGN_DEPT','其他公司测试部门','DEPARTMENT',51)");
                    seedSql(c, s, migrated, "UPDATE auth_org_membership SET org_id=83 WHERE user_id=104");
                    // 同公司独立买方经纪，不能借管理身份代表另一侧确认。
                    seedSql(c, s, migrated, "INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) SELECT 105,'pilot-buyer',password_hash,'合成买方经纪','BROKER',tenant_code,0 FROM user_account WHERE id=103");
                    seedSql(c, s, migrated, "INSERT INTO auth_user_authorization_state(user_id,status) VALUES(105,'ACTIVE')");
                    seedSql(c, s, migrated, "INSERT INTO auth_user_role(user_id,role_id) VALUES(105,13)");
                    seedSql(c, s, migrated, "INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(105,81,1)");
                    seedSql(c, s, migrated, "INSERT INTO auth_user_business_identity VALUES(105,'BROKER',403)");
                    if (args[4].equals("listing-source-case")) {
                        seedSql(c, s, migrated, "INSERT INTO auth_role(id,role_code,role_name) VALUES(17,'EXACT_CASE_RIGHTS_REVIEW','合成成交用权审核')");
                        seedSql(c, s, migrated, "INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) SELECT 108,'pilot-case-rights',password_hash,'合成成交用权审核','EXACT_CASE_RIGHTS_REVIEW',tenant_code,0 FROM user_account WHERE id=103");
                        seedSql(c, s, migrated, "INSERT INTO auth_user_authorization_state(user_id,status) VALUES(108,'ACTIVE')");
                        seedSql(c, s, migrated, "INSERT INTO auth_user_role(user_id,role_id) VALUES(108,17)");
                        seedSql(c, s, migrated, "INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(108,81,1)");
                        seedSql(c, s, migrated, "INSERT INTO auth_permission(permission_code,domain,operation) VALUES ('marketing.draft.review.own','marketing','draft.review.own')");
                        seedSql(c, s, migrated, "INSERT INTO auth_role_permission VALUES (17,'marketing.campaign.rights.review'),(13,'marketing.draft.review.own')");
                    }
                    seedSql(c, s, migrated, "INSERT INTO auth_role(id,role_code,role_name) VALUES(15,'SIGN_REVIEW','合成签约审核'),(16,'TRANSFER_REVIEW','合成过户审核')");
                    seedSql(c, s, migrated, "INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) SELECT 106,'pilot-sign-review',password_hash,'合成签约审核','SIGN_REVIEW',tenant_code,0 FROM user_account WHERE id=103");
                    seedSql(c, s, migrated, "INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) SELECT 107,'pilot-transfer-review',password_hash,'合成过户审核','TRANSFER_REVIEW',tenant_code,0 FROM user_account WHERE id=103");
                    seedSql(c, s, migrated, "INSERT INTO auth_user_authorization_state(user_id,status) VALUES(106,'ACTIVE'),(107,'ACTIVE')");
                    seedSql(c, s, migrated, "INSERT INTO auth_user_role(user_id,role_id) VALUES(106,15),(107,16)");
                    seedSql(c, s, migrated, "INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(106,81,1),(107,81,1)");
                    seedSql(c, s, migrated, "INSERT INTO auth_permission(permission_code,domain,operation) VALUES ('listing.transfer.evidence.write.own','listing','transfer.evidence.write.own'),('listing.signing.review.read','listing','signing.review.read'),('listing.signing.review.approve','listing','signing.review.approve'),('listing.transfer.evidence.review.read','listing','transfer.evidence.review.read'),('listing.transfer.evidence.return','listing','transfer.evidence.return'),('listing.transfer.complete','listing','transfer.complete')");
                    seedSql(c, s, migrated, "INSERT INTO auth_role_permission VALUES (13,'listing.transfer.evidence.write.own'),(15,'listing.signing.review.read'),(15,'listing.signing.review.approve'),(16,'listing.transfer.evidence.review.read'),(16,'listing.transfer.evidence.return'),(16,'listing.transfer.complete')");
                    seedSql(c, s, migrated, "INSERT INTO auth_permission(permission_code,domain,operation) VALUES ('listing.signing.collaboration.invite.own','listing','signing.collaboration.invite.own'),('listing.signing.collaboration.receive.own','listing','signing.collaboration.receive.own')");
                    seedSql(c, s, migrated, "INSERT INTO auth_role_permission VALUES (13,'listing.signing.collaboration.invite.own'),(13,'listing.signing.collaboration.receive.own'),(14,'listing.signing.collaboration.receive.own')");
                    seedSql(c, s, migrated, "INSERT INTO auth_permission(permission_code,domain,operation) VALUES ('listing.signing.collaboration.buyer.confirm.own','listing','signing.collaboration.buyer.confirm.own'),('listing.signing.collaboration.seller.confirm.own','listing','signing.collaboration.seller.confirm.own'),('customer.identity.attest.own','customer','identity.attest.own'),('customer.signing.identity.own','customer','signing.identity.own'),('listing.signing.collaboration.registration.check.own','listing','signing.collaboration.registration.check.own'),('listing.signing.collaboration.registration.write.own','listing','signing.collaboration.registration.write.own'),('listing.signing.register.own','listing','signing.register.own')");
                    seedSql(c, s, migrated, "INSERT INTO auth_role_permission VALUES (13,'listing.signing.collaboration.buyer.confirm.own'),(13,'listing.signing.collaboration.seller.confirm.own'),(13,'customer.identity.attest.own'),(13,'customer.signing.identity.own'),(13,'listing.signing.collaboration.registration.check.own'),(13,'listing.signing.collaboration.registration.write.own'),(13,'listing.signing.register.own')");
                    if (args.length == 6 && "customer-identity-updates".equals(args[5])) {
                        seedSql(c, s, migrated, "INSERT INTO auth_permission(permission_code,domain,operation) VALUES ('customer.identity.read.own','customer','identity.read.own'),('customer.update.own','customer','update.own')");
                        seedSql(c, s, migrated, "INSERT INTO auth_role_permission VALUES (13,'customer.identity.read.own'),(13,'customer.update.own')");
                    }

                }
            }
            return;
        }
        if (args[0].equals("ledger")) {
            var result = new ObjectMapper().readTree(Path.of(args[2]).toFile());
            try (var c = DriverManager.getConnection(args[1], "sa", "")) {
                c.setReadOnly(true);
                // 独立读回相同案例、同部门账号绑定、审核人及图文权利；所有拒绝和重放均不能增写。
                expect(c, 1, "SELECT COUNT(*) FROM marketing_case_body_right");
                expect(c, 1, "SELECT COUNT(*) FROM marketing_publication_right");
                expect(c, 1, "SELECT COUNT(*) FROM marketing_case_final_approval");
                var queue = result.path("queueReceipt");
                boolean enqueued = !queue.isMissingNode() && !queue.isNull();
                expect(c, enqueued ? 1 : 0, "SELECT COUNT(*) FROM marketing_publication_delivery_attempt");
                if (enqueued) {
                    expect(c, 1, """
                            SELECT COUNT(*) FROM marketing_publication_delivery_attempt a
                            JOIN marketing_publication_delivery_use u ON u.attempt_id=a.attempt_id
                            JOIN marketing_case_final_approval f ON a.plan_id=f.decision_id
                            WHERE a.attempt_id=? AND a.receipt_id=? AND a.platform='PUBLICATION_MQ'
                              AND a.status='ENQUEUED' AND a.external_id IS NULL
                              AND a.actor_user_id=103 AND a.department_id=81 AND a.account_id=7 AND a.binding_version=1
                              AND a.content_id=f.draft_id AND a.content_revision=f.revision AND a.content_hash=f.frozen_hash
                              AND f.decision_id=? AND u.right_id=f.image_right_id
                            """, queue.path("queueMessageKey").asText(), queue.path("receiptId").asText(),
                            result.get("decision").asText());
                }
                expect(c, 1, """
                        SELECT COUNT(*) FROM marketing_case_final_approval f
                        JOIN marketing_case_body_right b ON b.right_id=f.body_right_id
                        JOIN marketing_publication_right p ON p.right_id=f.image_right_id
                        WHERE f.decision_id=? AND f.draft_id=? AND f.packet_id=? AND f.preview_hash=? AND f.revision=?
                          AND b.right_id=? AND p.right_id=? AND f.account_id=7 AND f.binding_version=1
                          AND f.owner_user_id=103 AND f.reviewer_user_id=102
                          AND b.account_id=f.account_id AND p.account_id=f.account_id
                          AND b.binding_version=f.binding_version AND p.binding_version=f.binding_version
                          AND b.draft_id=f.draft_id AND p.content_id=f.draft_id
                          AND b.revision=f.revision AND p.content_revision=f.revision
                          AND b.body_hash=f.body_hash AND p.content_hash=f.frozen_hash
                          AND b.reviewer_user_id=f.reviewer_user_id AND p.approved_by=f.reviewer_user_id
                        """, result.get("decision").asText(), result.get("draftId").asText(),
                        result.get("packetId").asText(), result.get("previewSha256").asText(),
                        result.get("revision").asLong(), result.get("body").asText(), result.get("image").asText());
            }
            System.out.println("PACKAGED_MARKETING_CASE_RIGHTS_LEDGER_OK");
            return;
        }
        var key = ServiceIdentityCrypto.decodePublicKey(Files.readString(Path.of(args[1])).trim());
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var json = new ObjectMapper();
        http.createContext("/marketing/", exchange -> {
            int status = 500;
            byte[] bytes = "{}".getBytes();
            try {
                var headers = exchange.getRequestHeaders();
                var token = headers.getFirst("Authorization").substring("Bearer ".length());
                var binding = AuthzWireCodec.decodeBinding(headers.getFirst(AuthzTransportHeaders.REQUEST_BINDING_HEADER));
                var response = AuthzWireCodec.decodeResponse(headers.getFirst(AuthzTransportHeaders.RESPONSE_HEADER));
                // 探针独立验签实际转发的请求字节，只返回签发事实，不执行营销写操作。
                var uri = exchange.getRequestURI();
                AuthzWireCodec.verifyIngress(response,binding,token,"marketing-content-service",
                    exchange.getRequestMethod(),uri.getRawPath(),AuthzWireCodec.parseQuery(uri.getRawQuery()),
                    exchange.getRequestBody().readAllBytes(),Map.of("auth-rehearsal",key),Instant.now());
                var ctx = response.context();
                var dept = ctx.businessIdentities().getOrDefault("DEPARTMENT",0L);
                boolean rights = ctx.allowedOperations().contains(RIGHTS);
                boolean publish = ctx.allowedOperations().contains(PUBLISH);
                status = rights && dept == 81 ? 200 : 403;
                bytes = json.writeValueAsBytes(Map.of("actor",ctx.actorId(),"department",dept,
                    "broker",ctx.businessIdentities().getOrDefault("BROKER",0L),
                    "rights",rights,"publish",publish,"revision",ctx.permissionRevision(),
                    "spoofRemoved",headers.getFirst("X-Actor-Id")==null));
            } catch(Exception e) {
                System.err.println("PROBE_FAILED "+e.getClass().getName());
            }
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(status,bytes.length);
            try(var output = exchange.getResponseBody()){ output.write(bytes); }
        });
        http.start();
        Files.writeString(Path.of(args[2]), Integer.toString(http.getAddress().getPort()));
    }
    private static void expect(Connection c, int wanted, String sql, Object... binds) throws SQLException {
        try (var stmt = c.prepareStatement(sql)) {
            for (int i = 0; i < binds.length; i++) stmt.setObject(i + 1, binds[i]);
            try (var rows = stmt.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != wanted) throw new AssertionError("营销用权台账与预期不符");
            }
        }
    }

}
