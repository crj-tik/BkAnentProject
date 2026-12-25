customer_role19_verify(){
    [[ -f "$w/customer-role18-isolated" && "${#app_names[@]}" == 4 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-shared-owner-contact.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/customer-shared-owner-contact-auth.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code IN('customer.owner.contact.update.own','customer.owner.contact.update.all')")" == 0 ]]
    role19_snapshot(){
        {
            sale_mysql_root bk_customer -e "SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code;
                SELECT * FROM customer_person_source ORDER BY profile_id; SELECT * FROM customer_identity_attestation ORDER BY profile_id;
                SELECT * FROM customer_profile_original_store ORDER BY profile_id; SELECT * FROM customer_listing_inquiry ORDER BY id;
                SELECT * FROM customer_buyer_project_relationship ORDER BY person_id,project_key";
            sale_mysql_root bk_listing -e "SELECT * FROM listing_info ORDER BY id; SELECT * FROM listing_signing_registration ORDER BY signing_id";
        } | sha256sum | cut -d' ' -f1
    }
    role19_snapshot > "$w/customer-role19-original"
    printf 'DISPOSABLE_CUSTOMER_ROLE19\n' > "$w/customer-role19-isolated"
    python3 "$p/packaged-customer-role19-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    diff -q "$w/customer-role19-original" <(role19_snapshot)
    local oa ob oc
    read -r oa ob oc < <(python3 -c 'import json,sys;d=json.load(open(sys.argv[1]));print(*(d[k] for k in ("ownerA","ownerB","ownerC")))' "$w/customer-role19-witness.json")
    for x in "$oa" "$ob" "$oc"; do [[ "$x" =~ ^[1-9][0-9]{0,17}$ ]]; done
    [[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT person_id),':',COUNT(DISTINCT mobile)) FROM customer_person_source s JOIN customer_profile p ON p.id=s.profile_id WHERE s.profile_id IN($oa,$ob)")" == 2:1:2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT person_id),':',SUM(actor_user_id=101),':',SUM(actor_user_id IN(103,105))) FROM customer_person_shared_contact_change")" == 5:2:1:4 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_shared_contact c JOIN customer_person p ON p.person_id=c.person_id WHERE c.confirmed_version=p.person_version")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_shared_contact_change WHERE resulting_version<>prior_version+1 OR permission_revision<1 OR recorded_ms<1 OR company_id<1")" == 0 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code IN('customer.owner.contact.update.own','customer.owner.contact.update.all')")" == 0 ]]
    echo CUSTOMER_ROLE19_NATIVE_PHYSICAL_EXACT_SHARED_VERSIONS_ACTORS_AUDIT_AND_ALL_ORIGINAL_SOURCE_FACTS_UNCHANGED_OK | tee -a "$logs/result.log"
}
