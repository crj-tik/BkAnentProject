import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedCustomerIdentityLedger {
    public static void main(String[] args) throws Exception {
        var evidence = new ObjectMapper().readTree(Path.of(args[2]).toFile());
        var seller = evidence.path("seller").asText();
        var oldBuyer = evidence.path("buyerBefore").asText();
        var newBuyer = evidence.path("buyerAfter").asText();
        var collaboration = evidence.path("collaborationId").asText();
        try (var db = DriverManager.getConnection(args[0], "bk_sale_customer_reader", System.getenv("BK_SALE_CUSTOMER_MYSQL_READ_PW"))) {
            db.setReadOnly(true);
            // 新版本只能凭重新核验产生，历史行单列，不能改写成当前凭据。
            int profiles = evidence.path("expectedProfileCount").asInt(2);
            boolean selection = evidence.path("caseSelectionProbe").asBoolean(false);
            boolean alternatives = evidence.path("caseAlternativesProbe").asBoolean(false);
            if ((selection && (profiles != 4 || !alternatives)) || (!selection && profiles != 2 && profiles != 3)) {
                throw new AssertionError("隔离档案数量无效");
            }
            exact(db, profiles, "SELECT COUNT(*) FROM customer_profile");
            if (alternatives) {
                exact(db, selection ? 1 : 0, "SELECT COUNT(*) FROM customer_listing_inquiry");
            }
            exact(db, 2, "SELECT COUNT(*) FROM customer_identity_attestation");
            exact(db, 1, "SELECT COUNT(*) FROM customer_identity_attestation_history");
            exact(db, 1, """
                    SELECT COUNT(*) FROM customer_identity_attestation e JOIN customer_profile p ON p.id=e.profile_id
                    WHERE p.id=70001 AND p.owner_user_id=103 AND p.identity_revision=0
                      AND e.attestation_id=? AND e.verified_by_user_id=103
                    """, seller);
            exact(db, 1, """
                    SELECT COUNT(*) FROM customer_identity_attestation e JOIN customer_profile p ON p.id=e.profile_id
                    JOIN customer_identity_attestation_history h ON h.profile_id=p.id
                    WHERE p.id=70002 AND p.owner_user_id=105 AND p.identity_revision=1 AND e.attestation_id=? AND h.attestation_id=?
                      AND e.verified_by_user_id=105 AND h.verified_by_user_id=105
                      AND h.superseded_at_ms=e.verified_at_ms AND h.profile_fingerprint<>e.profile_fingerprint
                    """, newBuyer, oldBuyer);
        }
        try (var listing = DriverManager.getConnection(args[1], "bk_sale_listing_reader", System.getenv("BK_SALE_LISTING_MYSQL_READ_PW"))) {
            listing.setReadOnly(true);
            exact(listing, 1, """
                    SELECT COUNT(*) FROM listing_signing_buyer_confirmation b
                    JOIN listing_signing_seller_confirmation s ON s.collaboration_id=b.collaboration_id
                    JOIN listing_signing_collaboration_registration r ON r.collaboration_id=b.collaboration_id
                    JOIN listing_transfer_completion t ON t.signing_id=r.signing_id
                    WHERE b.collaboration_id=? AND b.buyer_profile_id=70002 AND b.buyer_attestation_id=?
                      AND b.buyer_identity_revision=1 AND s.seller_profile_id=70001
                      AND s.seller_attestation_id=? AND s.seller_identity_revision=0
                    """, collaboration, newBuyer, seller);
        }
        System.out.println("PACKAGED_NATIVE_CUSTOMER_LEDGER_OK");
    }

    private static void exact(Connection db, int expected, String sql, Object... values) throws Exception {
        try (var query = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) query.setObject(i + 1, values[i]);
            try (var rows = query.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != expected) throw new AssertionError("原客户核验未与签约过户证据对齐");
            }
        }
    }
}
