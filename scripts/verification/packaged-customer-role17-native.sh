customer_role17_verify(){
    [[ -f "$w/customer-role16-isolated" && "${#app_names[@]}" == 4 ]]
    [[ "$(sale_mysql_root bk_listing < "$root/docker/mysql/checks/listing-physical-identity.sql")" == 1 ]]
    printf 'DISPOSABLE_CUSTOMER_ROLE17\n' > "$w/customer-role17-isolated"
    python3 "$p/packaged-customer-role17-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    local first second third oa ob oc cycle n
    read -r first second third oa ob oc cycle < <(python3 -c 'import json,sys;w=json.load(open(sys.argv[1]));print(*(w[k] for k in ("first","second","third","ownerA","ownerB","ownerC","cycle")))' "$w/customer-role17-witness.json")
    for n in "$first" "$second" "$third" "$oa" "$ob" "$oc" "$cycle";do [[ "$n" =~ ^[1-9][0-9]{0,17}$ ]];done
    [[ "$(sale_mysql_root bk_listing -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT physical_identity_key),':',COUNT(DISTINCT seller_first_attestation_ref)) FROM listing_info WHERE id IN($first,$second,$third)")" == 3:3:2 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info WHERE
        (id=$second AND owner_customer_id=$oa AND seller_first_owner_source_id=$oa AND seller_first_actor=103 AND seller_first_broker=401)
        OR (id=$first AND owner_customer_id=$ob AND seller_first_owner_source_id=$ob AND seller_first_actor=105 AND seller_first_broker=403)
        OR (id=$third AND owner_customer_id=$oc AND seller_first_owner_source_id=$oc AND seller_first_actor=105 AND seller_first_broker=403)")" == 3 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info WHERE id IN($first,$second,$third) AND seller_first_company=50 AND seller_first_store=881 AND seller_first_bound_ms>0 AND seller_first_source_revision IS NOT NULL AND LENGTH(seller_first_command_hash)=64")" == 3 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info WHERE project_name='十七独占合成楼盘' AND project_address='十七独占合成项目地址'")" == 3 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_command_receipt WHERE request_id='role17-unverified-origin'")" == 0 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_application_review WHERE listing_id=$first AND decision='APPROVE' AND listing_status='ON_SALE'")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_identity_attestation WHERE profile_id IN($oa,$ob,$oc)")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT person_id)) FROM customer_person_source WHERE profile_id IN($oa,$ob,$oc)")" == 3:2 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info a JOIN listing_info b ON a.seller_first_attestation_ref=b.seller_first_attestation_ref
        JOIN bk_customer.customer_owner_source_confirmation c ON c.profile_id=a.seller_first_owner_source_id
          AND c.identity_revision=a.seller_first_source_revision AND c.canonical_attestation_id=a.seller_first_attestation_ref
        JOIN bk_customer.customer_person_source bs ON bs.profile_id=b.seller_first_owner_source_id AND bs.person_id=c.person_id
        WHERE a.id=$second AND b.id=$first AND c.verified_by_user_id=103 AND a.seller_first_actor=103 AND b.seller_first_actor=105")" == 1 ]]
    customer_person15_assert_no_effective_fixture_grants
    echo CUSTOMER_ROLE17_NATIVE_PHYSICAL_THREE_UNIQUE_HOUSES_TWO_PROOFS_ORIGINAL_FIRST_AND_RELIST_RECEIPTS_OK | tee -a "$logs/result.log"
}
