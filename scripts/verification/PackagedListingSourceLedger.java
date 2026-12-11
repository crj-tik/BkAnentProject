import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedListingSourceLedger {
    public static void main(String[] args) throws Exception {
        var report = Files.readAllLines(Path.of(args[1]));
        var approved = report.stream().filter(line -> line.startsWith("LISTING_APPROVED ")).findFirst().orElseThrow().split(" ");
        long id = Long.parseLong(approved[1]);
        String reviewId = approved[3].substring("review=".length());
        try (var db = DriverManager.getConnection(args[0], "sa", "")) {
            db.setReadOnly(true);
            exact(db, 1, "SELECT COUNT(*) FROM listing_info");
            // 登记、批准与调价必须指向同一房源，批准回执不能被后续调价改写。
            exact(db, 1, """
                    SELECT COUNT(*) FROM listing_info l
                    JOIN listing_application_review r ON r.listing_id=l.id
                    JOIN listing_correction_record c ON c.listing_id=l.id
                    WHERE l.id=? AND r.review_id=? AND l.owner_user_id=103 AND l.owner_customer_id=70001
                      AND l.status='ON_SALE' AND l.version=2 AND l.asking_price_yuan=?
                      AND r.reviewer_user_id=102 AND r.resulting_version=1 AND r.decision='APPROVE'
                      AND c.operator_user_id=103 AND c.previous_version=1 AND c.resulting_version=2
                    """, id, reviewId, new BigDecimal("9600000.01"));
            exact(db, 0, "SELECT COUNT(*) FROM listing_transfer_completion");
        }
        System.out.println("PACKAGED_LISTING_SOURCE_LEDGER_OK");
    }

    private static void exact(Connection db, int expected, String sql, Object... values) throws Exception {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != expected) throw new AssertionError("源头台账与接口回执不符");
            }
        }
    }
}
