package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.marketing.draft.MarketingPendingReviewReader;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.EvidencePair;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.Ref;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** 本域当前待审事项与现行归档的匿名关联；只用于逐项收讫。 */
final class MarketingPendingReviewReceiptSource {
    private static final ObjectMapper JSON=new ObjectMapper();
    private MarketingPendingReviewReceiptSource() { }

    record Item(String opaqueRef,String version,Instant until) { }
    record Coverage(boolean blocked,List<Item> items) { }

    static Coverage read(JdbcTemplate jdbc,Ref ref,EvidencePair pair,Instant now) {
        var who=pair.subject();
        var source=MarketingPendingReviewReader.read(jdbc,JSON,who.outgoing(),who.company(),ref.department(),now,500);
        var items=source.items().stream().map(row->{
            // 绑定原案版、原指派、接手人和服务器生成的挑战；不用明文稿号，也不能借别案或旧同版重提。
            String seed=String.join("\n","marketing-pending-review-item:v1",ref.assignment().toString(),
                    Long.toString(ref.version()),Long.toString(ref.department()),Long.toString(who.company()),
                    Long.toString(who.outgoing()),Long.toString(who.receiver()),Long.toString(who.broker()),
                    Long.toString(pair.assignment().version()),Long.toString(pair.duty().version()),row.content(),row.waitMessage(),row.challenge());
            var refBytes=ByteBuffer.wrap(HexFormat.of().parseHex(hash(seed)));
            var opaque=new UUID(refBytes.getLong(),refBytes.getLong()).toString();
            String version=hash(seed+"\n"+row.revision()+"\n"+row.hash());
            var until=jdbc.queryForObject("""
                    SELECT review_expires_at FROM marketing_workflow_draft
                    WHERE content_id=? AND owner_user_id=? AND current_revision=?
                    """,(rs,n)->rs.getTimestamp(1).toInstant(),row.content(),who.outgoing(),row.revision());
            return new Item(opaque,version,until);
        }).toList();
        return new Coverage(source.blocked(),items);
    }

    private static String hash(String value) {
        return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));
    }
}
