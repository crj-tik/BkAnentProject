# 同一独占四服务入口，1.3 实际业务而非重跑 1.2。
customer_identity13_prepare(){
    [[ -f "$w/customer-match12-isolated" && "$mode" == --source-only ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_permission WHERE active=1 AND permission_code IN
       ('customer.temporary-buyer.verify.own','customer.temporary-buyer.read.own','customer.temporary-buyer.link.own',
        'customer.temporary-buyer.archive.identity','customer.identity.attest.own','customer.identity.read.own',
        'customer.viewing.write.own','customer.viewing.read.own','listing.viewing.appointment.write.own',
        'listing.viewing.appointment.read.own','listing.viewing.appointment.cancel.own','customer.temporary-buyer.appointment.source.own',
        'customer.inquiry.write.own')" )" == 13 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_identity_attestation')" == 0 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_temporary_buyer_owner')" == 0 ]]
    printf 'DISPOSABLE_CUSTOMER_IDENTITY13\n' > "$w/customer-identity13-isolated"
    echo CUSTOMER_IDENTITY13_NATIVE_FRESH_MANAGED_SCOPE_NO_EXISTING_IDENTITIES_OK
}
customer_identity13_verify(){
    [[ -f "$w/customer-identity13-isolated" && "${#app_names[@]}" == 4 ]]
    python3 "$p/packaged-customer-identity13-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    local a_ref b_ref other_ref rival_ref buyer other_buyer race1 race2 a_trip b_trip formal_trip appointment listing_id b_listing_id
    read -r a_ref b_ref other_ref rival_ref buyer other_buyer race1 race2 a_trip b_trip formal_trip appointment listing_id b_listing_id < <(python3 -c 'import json,sys; w=json.load(open(sys.argv[1])); print(*(w[k] for k in ("aRef","bRef","otherRef","rivalRef","buyer","otherBuyer","race1","race2","aTrip","bTrip","formalTrip","appointment","listing","bListing")))' "$w/customer-identity13-witness.json")
    for id in "$buyer" "$other_buyer" "$race1" "$race2" "$listing_id" "$b_listing_id"; do [[ "$id" =~ ^[1-9][0-9]{0,17}$ ]]; done
    for ref in "$a_ref" "$b_ref" "$other_ref" "$rival_ref" "$a_trip" "$b_trip" "$formal_trip" "$appointment"; do [[ "$ref" =~ ^[a-f0-9-]{36}$ ]]; done
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(DISTINCT contact_lookup_key) FROM customer_temporary_buyer_owner WHERE buyer_ref IN ('$a_ref','$b_ref','$other_ref')")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(DISTINCT contact_lookup_key) FROM customer_temporary_buyer_owner WHERE buyer_ref IN ('$a_ref','$rival_ref')")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_identity_attestation WHERE profile_id IN ($buyer,$other_buyer)")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_identity_attestation WHERE profile_id IN ($race1,$race2)")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_temporary_buyer_link WHERE temporary_buyer_ref IN ('$a_ref','$b_ref') AND formal_profile_id=$buyer")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_temporary_buyer_link")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_temporary_buyer_link_receipt")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_temporary_actual_viewing_trip WHERE (trip_id='$a_trip' AND temporary_buyer_ref='$a_ref' AND owner_user_id=103) OR (trip_id='$b_trip' AND temporary_buyer_ref='$b_ref' AND owner_user_id=105)")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_actual_viewing_trip WHERE trip_id='$formal_trip' AND buyer_id=$buyer AND owner_user_id=103")" == 1 ]]
    [[ "$listing_id" != "$b_listing_id" ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info WHERE status='ON_SALE' AND deleted=0
        AND ((id=$listing_id AND owner_user_id=103) OR (id=$b_listing_id AND owner_user_id=105))")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_temporary_actual_viewing_item
        WHERE (trip_id='$a_trip' AND listing_id=$listing_id) OR (trip_id='$b_trip' AND listing_id=$b_listing_id)")" == 2 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_temporary_viewing_appointment WHERE appointment_id='$appointment' AND temporary_buyer_ref='$b_ref' AND actor_user_id=105 AND listing_id=$b_listing_id")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_creation_origin WHERE profile_id IN ($buyer,$other_buyer,$race1,$race2) AND company_id=50")" == 4 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT (SELECT COUNT(*) FROM customer_profile_creation_origin WHERE profile_id=70041)+(SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id=70041)")" == 0 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-single-profile-role.sql")" == 1 ]]
    echo CUSTOMER_IDENTITY13_NATIVE_PHYSICAL_UNIQUE_ATTESTATION_ORIGINAL_LINKS_TRIPS_APPOINTMENT_SCOPE_AND_NO_GUESSED_HISTORY_OK | tee -a "$logs/result.log"
}
