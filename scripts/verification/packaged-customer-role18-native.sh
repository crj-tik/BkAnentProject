customer_role18_verify(){
    [[ -f "$w/customer-role17-isolated" && "${#app_names[@]}" == 4 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-buyer-source-confirmation.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-buyer-project-attribution.sql")" == 1 ]]
    printf 'DISPOSABLE_CUSTOMER_ROLE18\n' > "$w/customer-role18-isolated"
    python3 "$p/packaged-customer-role18-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    local ba bb singleSource dualSource old first later independent raceA raceB originalOwner singleInquiry dualInquiry singleSign dualSign id
    read -r ba bb singleSource dualSource old first later independent raceA raceB originalOwner singleInquiry dualInquiry singleSign dualSign < <(
        python3 -c 'import json,sys;d=json.load(open(sys.argv[1]));print(*(d[k] for k in ("ba","bb","singleSource","dualSource","old","first","later","independent","raceA","raceB","originalOwner","singleInquiry","dualInquiry","singleSign","dualSign")))' "$w/customer-role18-witness.json")
    for id in "$ba" "$bb" "$singleSource" "$dualSource" "$old" "$first" "$later" "$independent" "$raceA" "$raceB" "$originalOwner" "$singleInquiry" "$dualInquiry"; do [[ "$id" =~ ^[1-9][0-9]{0,17}$ ]]; done
    [[ "$singleSign" =~ ^[0-9a-f-]{36}$ && "$dualSign" =~ ^[0-9a-f-]{36}$ ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_inquiry WHERE inquiry_id=$old AND attribution_state='UNVERIFIED_BUYER' AND person_id IS NULL")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT person_id),':',COUNT(DISTINCT project_key))
      FROM customer_buyer_project_inquiry WHERE inquiry_id IN($first,$later,$independent) AND final_project_proof IS NOT NULL")" == 3:1:2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_relationship WHERE
        (first_inquiry_id=$first AND first_source_profile_id=$ba AND first_actor=103 AND first_broker=401)
        OR(first_inquiry_id=$independent AND first_source_profile_id=$bb AND first_actor=105 AND first_broker=403)")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_relationship WHERE first_inquiry_id=$later")" == 0 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT person_id),':',COUNT(DISTINCT role_code))
        FROM customer_person_source WHERE profile_id IN($ba,$bb,$originalOwner)")" == 3:1:2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT person_id),':',COUNT(DISTINCT project_key),
        ':',SUM(attribution_state='FIRST_CONFIRMED'),':',SUM(attribution_state='NOT_FIRST'))
        FROM customer_buyer_project_inquiry WHERE inquiry_id IN($raceA,$raceB) AND effective_ms>0 AND final_project_proof IS NOT NULL")" == 2:1:1:1:1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_relationship r
        JOIN customer_buyer_project_inquiry q ON q.inquiry_id=r.first_inquiry_id AND q.person_id=r.person_id AND q.project_key=r.project_key
        WHERE r.first_inquiry_id IN($raceA,$raceB) AND q.attribution_state='FIRST_CONFIRMED'
        AND r.first_actor=q.actor_user_id AND r.first_broker=q.broker_id AND r.first_source_profile_id=q.source_profile_id")" == 1 ]]
    echo CUSTOMER_ROLE18_NATIVE_PHYSICAL_ORIGINAL_OWNER_SHARED_PERSON_AND_CONCURRENT_FIRST_UNIQUE_OK | tee -a "$logs/result.log"

    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_inquiry_command_receipt WHERE inquiry_id=$later AND status='REUSED' AND request_id='role18-reuse-other-house'")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_source_confirmation WHERE profile_id=$bb")" == 1 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
        WHERE (r.signing_id='$singleSign' AND d.buyer_profile_id=$singleSource)
            OR (r.signing_id='$dualSign' AND d.buyer_profile_id=$dualSource)")" == 2 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
        JOIN bk_customer.customer_buyer_project_inquiry q ON q.source_profile_id=d.buyer_profile_id AND q.listing_id=d.listing_id
        WHERE ((r.signing_id='$singleSign' AND q.inquiry_id=$singleInquiry) OR (r.signing_id='$dualSign' AND q.inquiry_id=$dualInquiry))
        AND q.attribution_state='FIRST_CONFIRMED' AND q.effective_ms>0 AND r.registered_ms>q.effective_ms")" == 2 ]]
    customer_person15_assert_no_effective_fixture_grants
    echo CUSTOMER_ROLE18_NATIVE_PHYSICAL_REAL_ONE_PERSON_PROJECT_FIRST_SOURCE_REUSE_AND_TWO_SIGN_RECEIPTS_OK | tee -a "$logs/result.log"
}
