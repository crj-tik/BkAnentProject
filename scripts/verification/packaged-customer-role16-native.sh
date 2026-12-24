customer_role16_verify(){
    [[ -f "$w/customer-person15-isolated" && "${#app_names[@]}" == 4 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-person-role-projection.sql")" == 1 ]]
    local last_profile
    last_profile="$(sale_mysql_root bk_customer -e 'SELECT MAX(id) FROM customer_profile')"
    [[ "$last_profile" =~ ^[1-9][0-9]{0,17}$ ]]
    original_role16_facts(){
        # 新一轮允许原本人资料合法更新；原证件/源归属/原店/历史不改变。
        sale_mysql_root bk_customer -e "SELECT id,profile_type,owner_user_id,broker_id,identity_revision,created_at FROM customer_profile WHERE id<=$last_profile ORDER BY id;
            SELECT * FROM customer_profile_role WHERE profile_id<=$last_profile ORDER BY profile_id,role_code;
            SELECT * FROM customer_profile_creation_origin WHERE profile_id<=$last_profile ORDER BY profile_id;
            SELECT * FROM customer_profile_original_store WHERE profile_id<=$last_profile ORDER BY profile_id;
            SELECT * FROM customer_identity_attestation WHERE profile_id<=$last_profile ORDER BY profile_id;
            SELECT * FROM customer_identity_attestation_history ORDER BY attestation_id;
            SELECT * FROM customer_temporary_buyer_link ORDER BY temporary_buyer_ref;
            SELECT * FROM customer_actual_viewing_trip ORDER BY trip_id;
            SELECT * FROM customer_temporary_actual_viewing_trip ORDER BY trip_id;
            SELECT * FROM customer_person_source WHERE profile_id<=$last_profile ORDER BY profile_id;
            SELECT * FROM customer_person_identity WHERE canonical_profile_id<=$last_profile ORDER BY canonical_profile_id" | sha256sum | cut -d' ' -f1
    }
    original_role16_facts > "$w/role16-history-before"
    printf 'DISPOSABLE_CUSTOMER_ROLE16\n' > "$w/customer-role16-isolated"
    python3 "$p/packaged-customer-role16-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    diff -q "$w/role16-history-before" <(original_role16_facts)
    local person owner buyer buyer_a listing foreign winner n
    read -r person owner buyer buyer_a listing foreign winner < <(python3 -c 'import json,sys;w=json.load(open(sys.argv[1]));print(*(w[k] for k in ("person","owner","buyer","buyerA","listing","foreign","originalWinner")))' "$w/customer-role16-witness.json")
    [[ "$person" =~ ^[a-f0-9-]{36}$ ]]
    for n in "$owner" "$buyer" "$buyer_a" "$listing" "$foreign" "$winner";do [[ "$n" =~ ^[1-9][0-9]{0,17}$ ]];done
    [[ "$(sale_mysql_root bk_customer -e "SELECT GROUP_CONCAT(role_code ORDER BY role_code) FROM customer_person_role WHERE person_id='$person'")" == 'CUSTOMER,OWNER' ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT person_id),':',COUNT(DISTINCT provisional_person_id))
        FROM customer_person_source WHERE profile_id IN ($owner,$buyer,$buyer_a) AND person_id='$person'")" == 3:1:3 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_identity WHERE person_id='$person' AND canonical_profile_id=$winner")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_identity_attestation WHERE profile_id IN ($owner,$buyer,$buyer_a)")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_role WHERE
        (profile_id=$owner AND role_code='OWNER' AND owner_user_id=103 AND broker_id=401 AND role_version=1)
        OR (profile_id=$buyer AND role_code='CUSTOMER' AND owner_user_id=105 AND broker_id=403 AND role_version=1)
        OR (profile_id=$buyer_a AND role_code='CUSTOMER' AND owner_user_id=103 AND broker_id=401 AND role_version=1)")" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id IN ($owner,$buyer,$buyer_a) AND company_id=50 AND store_org_id=881")" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(DISTINCT mobile) FROM customer_profile WHERE id IN ($owner,$buyer,$buyer_a)")" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person WHERE person_id='$person' AND mobile='+12025550155'")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_source WHERE profile_id=$foreign AND person_id<> '$person'")" == 1 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info WHERE id=$listing AND owner_customer_id=$owner AND owner_user_id=103 AND status='ON_SALE' AND deleted=0")" == 1 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info WHERE owner_customer_id IN ($buyer,$buyer_a)")" == 0 ]]
    customer_person15_assert_no_effective_fixture_grants
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id
       JOIN auth_role_permission rp ON rp.role_id=r.id WHERE g.user_id IN(103,105) AND g.active=1 AND r.active=1 AND r.deleted=0
       AND rp.permission_code IN ('customer.read.all','customer.match.all')")" == 0 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-person-role-projection.sql")" == 1 ]]
    echo CUSTOMER_ROLE16_NATIVE_PHYSICAL_TWO_ROLE_SET_THREE_ORIGINAL_SOURCES_ONE_IDENTITY_OWNER_LISTING_REAL_HISTORY_OK | tee -a "$logs/result.log"
}
