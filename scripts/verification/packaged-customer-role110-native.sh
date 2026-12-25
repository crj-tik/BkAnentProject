customer_role110_verify(){
    [[ -f "$w/customer-role19-isolated" && "${#app_names[@]}" == 4 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-buyer-project-transfer.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/customer-buyer-project-transfer-auth.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='customer.buyer.project.transfer'")" == 0 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current")" == 0 ]]
    role110_snapshot(){
        {
            sale_mysql_root bk_customer -e "SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code;
                SELECT * FROM customer_person ORDER BY person_id; SELECT * FROM customer_person_source ORDER BY profile_id;
                SELECT * FROM customer_identity_attestation ORDER BY profile_id; SELECT * FROM customer_profile_original_store ORDER BY profile_id;
                SELECT * FROM customer_listing_inquiry ORDER BY id; SELECT * FROM customer_buyer_project_inquiry ORDER BY inquiry_id;
                SELECT * FROM customer_buyer_project_relationship ORDER BY person_id,project_key;
                SELECT * FROM customer_person_shared_contact ORDER BY person_id; SELECT * FROM customer_person_shared_contact_change ORDER BY actor_user_id,request_id";
            sale_mysql_root bk_listing -e "SELECT * FROM listing_info ORDER BY id; SELECT * FROM listing_signing_registration ORDER BY signing_id";
        } | sha256sum | cut -d' ' -f1
    }
    role110_snapshot > "$w/customer-role110-original"
    printf 'DISPOSABLE_CUSTOMER_ROLE110\n' > "$w/customer-role110-isolated"
    python3 "$p/packaged-customer-role110-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    diff -q "$w/customer-role110-original" <(role110_snapshot)
    local relation other former receiver source store
    read -r relation other former receiver source store < <(python3 -c 'import json,sys;d=json.load(open(sys.argv[1]));print(*(d[k] for k in ("relation","other","former","receiver","source","store")))' "$w/customer-role110-witness.json")
    for x in "$relation" "$other" "$former" "$receiver" "$source" "$store"; do [[ "$x" =~ ^[1-9][0-9]{0,17}$ ]]; done
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current WHERE first_inquiry_id=$relation AND current_actor=$former AND relation_version=3")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_transfer WHERE first_inquiry_id=$relation AND company_id=50 AND original_store=$store AND operator_permission_revision>0 AND target_permission_revision>0 AND resulting_version=prior_version+1")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_transfer WHERE first_inquiry_id=$relation AND ((prior_version=1 AND resulting_version=2 AND operator_user_id=101 AND prior_actor=$former AND next_actor=$receiver) OR (prior_version=2 AND resulting_version=3 AND operator_user_id=$receiver AND prior_actor=$receiver AND next_actor=$former))")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_transfer")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_relationship WHERE first_inquiry_id IN($relation,$other) AND first_actor=$former AND first_source_profile_id=$source AND first_store=$store")" == 2 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='customer.buyer.project.transfer'")" == 0 ]]
    echo CUSTOMER_ROLE110_NATIVE_PHYSICAL_EXACT_TWO_AUDITS_ONE_RELATION_OTHER_PROJECT_ORIGINAL_SOURCE_SIGNING_FIRST_UNCHANGED_OK | tee -a "$logs/result.log"
    # 单独证明现行合法原档删除的影响；不将该主动原档变更误计为转交副作用。
    role110_immutable(){
        sale_mysql_root bk_customer -e "SELECT * FROM customer_buyer_project_relationship ORDER BY person_id,project_key;
            SELECT * FROM customer_buyer_project_inquiry ORDER BY inquiry_id; SELECT * FROM customer_listing_inquiry ORDER BY id;
            SELECT * FROM customer_person_source ORDER BY profile_id; SELECT * FROM customer_identity_attestation ORDER BY profile_id" | sha256sum | cut -d' ' -f1
    }
    role110_immutable > "$w/customer-role110-before-delete"
    python3 "$p/packaged-customer-role110-delete-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    diff -q "$w/customer-role110-before-delete" <(role110_immutable)
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile WHERE id=$source AND deleted=1")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current WHERE first_inquiry_id=$relation AND current_actor=$receiver AND relation_version=4")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current WHERE first_inquiry_id=$other")" == 0 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_transfer WHERE first_inquiry_id=$relation")" == 3 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='customer.buyer.project.transfer'")" == 0 ]]
    echo CUSTOMER_ROLE110_NATIVE_PHYSICAL_LEGAL_SOFT_DELETE_ONLY_IMMUTABLE_FIRST_AND_CURRENT_ASSIGNMENT_PRESERVED_OK | tee -a "$logs/result.log"
}
