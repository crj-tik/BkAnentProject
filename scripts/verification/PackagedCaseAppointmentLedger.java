import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedCaseAppointmentLedger {
    public static void main(String[] args) throws Exception {
        var result = new ObjectMapper().readTree(Path.of(args[2]).toFile());
        long listing = result.path("listing").asLong();
        long inquiry = result.path("inquiry").asLong();
        long version = result.path("version").asLong();
        String temporary = result.path("temporaryBuyerRef").asText();
        try (var db = DriverManager.getConnection(args[0], "bk_sale_listing_reader",
                System.getenv("BK_SALE_LISTING_MYSQL_READ_PW"))) {
            db.setReadOnly(true);
            exact(db, 2, "SELECT COUNT(*) FROM listing_viewing_appointment");
            exact(db, 2, "SELECT COUNT(*) FROM listing_temporary_viewing_appointment");
            // 两个表都只保留在售与待审时的合法预约；获批后重放不能新增或改写事实。
            for (var row : result.path("accepted")) {
                String table;
                String key;
                Object source;
                if (row.has("inquiryId")) {
                    table = "listing_viewing_appointment";
                    key = "inquiry_id";
                    source = inquiry;
                } else {
                    table = "listing_temporary_viewing_appointment";
                    key = "temporary_buyer_ref";
                    source = temporary;
                }
                exact(db, 1, "SELECT COUNT(*) FROM " + table + " WHERE appointment_id=? AND request_id=? "
                        + "AND listing_id=? AND listing_version=? AND actor_user_id=103 AND broker_id=401 AND status='SCHEDULED' AND " + key + "=?",
                        row.path("appointmentId").asText(), row.path("requestId").asText(), listing, version, source);
            }
        }
        try (var db = DriverManager.getConnection(args[1], "bk_sale_customer_reader",
                System.getenv("BK_SALE_CUSTOMER_MYSQL_READ_PW"))) {
            db.setReadOnly(true);
            exact(db, 1, "SELECT COUNT(*) FROM customer_listing_inquiry");
            exact(db, 1, """
                    SELECT COUNT(*) FROM customer_listing_inquiry WHERE id=? AND listing_id=? AND customer_id=70003
                      AND owner_user_id=103 AND broker_id=401 AND validation_state='CONFIRMED'
                    """, inquiry, listing);
            exact(db, 1, "SELECT COUNT(*) FROM customer_temporary_buyer_owner WHERE buyer_ref=? AND owner_user_id=103 AND broker_id=401", temporary);
        }
        System.out.println("PACKAGED_CASE_APPOINTMENT_AND_INQUIRY_LEDGER_OK");
    }

    private static void exact(Connection db, int count, String sql, Object... values) throws Exception {
        try (var s = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            try (var rows = s.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != count) throw new AssertionError("咨询或预约台账不符合阶段边界");
            }
        }
    }
}
