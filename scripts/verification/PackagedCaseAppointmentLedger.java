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
        boolean selected = "SELECTED_CASE_ALTERNATIVE".equals(result.path("scenario").asText());
        if (selected && (listing == result.path("originalListing").asLong() || result.path("accepted").size() != 2)) {
            throw new AssertionError("选房预约必须指向另一套房的两次明示预约");
        }
        try (var db = DriverManager.getConnection(args[0], "bk_sale_listing_reader",
                System.getenv("BK_SALE_LISTING_MYSQL_READ_PW"))) {
            db.setReadOnly(true);
            exact(db, selected ? 1 : 2, "SELECT COUNT(*) FROM listing_viewing_appointment");
            exact(db, selected ? 1 : 2, "SELECT COUNT(*) FROM listing_temporary_viewing_appointment");
            // 仅保留明确且有效的实际预约；拒绝和同号重放都不能另记一条。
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
            if (selected) {
                exact(db, 1, "SELECT COUNT(*) FROM customer_inquiry_command_receipt");
                exact(db, 1, """
                        SELECT COUNT(*) FROM customer_inquiry_command_receipt
                        WHERE actor_user_id=103 AND request_id='selected-case-alternative-inquiry'
                          AND inquiry_id=? AND status='COMPLETED'
                        """, inquiry);
            }
        }
        System.out.println(selected ? "PACKAGED_CASE_SELECTION_INQUIRY_AND_APPOINTMENTS_LEDGER_OK"
                : "PACKAGED_CASE_APPOINTMENT_AND_INQUIRY_LEDGER_OK");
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
