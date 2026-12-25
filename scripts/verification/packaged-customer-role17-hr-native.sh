# 只扩展已经真实标准 HR 双案四域验收的物理账源断言；不改变审批、归属权限或接手流程。
customer_role17_hr_assert(){
    [[ -f "$w/customer-role17-hr-native" && -f "$w/hr-full-isolated" ]]
    local stage="$1" first="${2:-}" second="${3:-}" lid owner
    read -r lid owner < <(python3 -c 'import json,sys;d=json.load(open(sys.argv[1]));print(int(d["listing"]),int(d["profile"]))' "$w/hr-full-data")
    [[ "$lid:$owner" =~ ^[1-9][0-9]*:[1-9][0-9]*$ ]]
    local source
    source="$(sale_mysql_root bk_listing -e "SELECT SHA2(CONCAT_WS(':',id,physical_identity_key,physical_address_guard_key,
        seller_first_actor,seller_first_broker,seller_first_company,seller_first_store,seller_first_owner_source_id,
        seller_first_attestation_ref,seller_first_source_revision,seller_first_bound_ms,seller_first_command_hash),256)
        FROM listing_info WHERE id=$lid AND owner_user_id=103 AND broker_id=401
        AND seller_first_actor=103 AND seller_first_broker=401 AND seller_first_company=50 AND seller_first_store=881
        AND seller_first_owner_source_id=$owner AND seller_first_attestation_ref IS NOT NULL
        AND seller_first_source_revision IS NOT NULL AND seller_first_bound_ms>0
        AND LENGTH(physical_identity_key)=64 AND LENGTH(physical_address_guard_key)=64")"
    [[ "$source" =~ ^[0-9a-f]{64}$ ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info l JOIN bk_customer.customer_identity_attestation a
        ON a.profile_id=l.seller_first_owner_source_id AND CAST(a.attestation_id AS BINARY)=CAST(l.seller_first_attestation_ref AS BINARY)
        WHERE l.id=$lid AND l.seller_first_owner_source_id=$owner")" == 1 ]]
    if [[ "$stage" == initial ]]; then
        printf '%s\n' "$source" > "$w/customer-role17-hr-first"
    else
        [[ "$source" == "$(cat "$w/customer-role17-hr-first")" && "$first" =~ ^[0-9a-f-]{36}$ ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_registered_property_handler
            WHERE listing_id=$lid AND case_ref='$first' AND original_actor=103 AND original_store=881
              AND next_actor=105 AND effect_id IS NOT NULL")" == 1 ]]
        if [[ "$stage" == second-warm || "$stage" == second-cold ]]; then
            [[ "$second" =~ ^[0-9a-f-]{36}$ && "$second" != "$first" ]]
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_successor_handler
                WHERE listing_id=$lid AND member_kind='REGISTERED_PROPERTY' AND case_ref='$second' AND original_actor=103
                  AND original_store=881 AND previous_actor=105 AND next_actor=236 AND next_broker=436 AND effect_id IS NOT NULL")" == 1 ]]
        fi
    fi
    if [[ -f "$w/customer-role18-hr-native" ]]; then
        local buyer inquiry expected_owner expected_broker first_digest
        read -r buyer inquiry < <(python3 -c 'import json,sys;d=json.load(open(sys.argv[1]));print(int(d["buyer"]),int(d["inquiry"]))' "$w/hr-full-data")
        [[ "$buyer:$inquiry" =~ ^[1-9][0-9]*:[1-9][0-9]*$ ]]
        first_digest="$(sale_mysql_root bk_customer -e "SELECT SHA2(CONCAT_WS(':',person_id,project_key,address_guard_key,
            first_inquiry_id,first_source_profile_id,first_source_revision,first_attestation_id,first_actor,first_broker,first_company,
            first_store,first_listing_id,first_listing_version,first_project_proof,first_effective_ms),256)
            FROM customer_buyer_project_relationship WHERE first_inquiry_id=$inquiry AND first_source_profile_id=$buyer
            AND first_actor=103 AND first_broker=401 AND first_company=50 AND first_store=881")"
        [[ "$first_digest" =~ ^[0-9a-f]{64}$ ]]
        case "$stage" in
            initial) printf '%s\n' "$first_digest" > "$w/customer-role18-hr-first"; expected_owner=103; expected_broker=401;;
            first-cold) expected_owner=105; expected_broker=403;;
            second-warm|second-cold) expected_owner=236; expected_broker=436;;
            *) return 1;;
        esac
        [[ "$first_digest" == "$(cat "$w/customer-role18-hr-first")" ]]
        [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_listing_inquiry q
            JOIN customer_buyer_project_inquiry a ON a.inquiry_id=q.id JOIN customer_buyer_project_relationship f ON f.first_inquiry_id=q.id
            WHERE q.id=$inquiry AND q.customer_id=$buyer AND q.owner_user_id=$expected_owner AND q.broker_id=$expected_broker
            AND q.deleted=0 AND a.attribution_state='FIRST_CONFIRMED' AND a.actor_user_id=103 AND a.broker_id=401
            AND a.source_profile_id=$buyer AND a.person_id=f.person_id AND a.project_key=f.project_key")" == 1 ]]
        if [[ -f "$w/customer-role110-hr-native" ]]; then
            local transferred own unrelated
            transferred="$(python3 -c 'import json,sys;print(int(json.load(open(sys.argv[1]))["relation"]))' "$w/role110-hr-independent.json")"
            [[ "$transferred" =~ ^[1-9][0-9]*$ && "$transferred" != "$inquiry" ]]
            local digest
            digest="$(sale_mysql_root bk_customer -e "SELECT SHA2(CONCAT_WS(':',person_id,project_key,address_guard_key,
                  first_inquiry_id,first_source_profile_id,first_source_revision,first_attestation_id,first_actor,first_broker,
                  first_company,first_store,first_listing_id,first_listing_version,first_project_proof,first_effective_ms),256)
                  FROM customer_buyer_project_relationship WHERE first_inquiry_id=$transferred AND first_actor=103 AND first_store=881")"
            [[ "$digest" =~ ^[0-9a-f]{64}$ ]]
            if [[ "$stage" == initial ]]; then
                echo "$digest" > "$w/role110-hr-independent-first"
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current WHERE first_inquiry_id=$inquiry")" == 0 ]]
            else
                [[ "$digest" == "$(cat "$w/role110-hr-independent-first")" ]]
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_hr_case_fence WHERE case_ref='$first' AND resource_kind='PROJECT' AND resource_id=$inquiry AND original_owner=103 AND next_owner=105")" == 1 ]]
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_hr_case_fence WHERE case_ref='$first' AND resource_kind='PROJECT' AND resource_id=$transferred")" == 0 ]]
            fi
            if [[ "$stage" == initial || "$stage" == first-cold ]]; then
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current WHERE first_inquiry_id=$transferred AND current_actor=105 AND current_broker=403 AND relation_version=2")" == 1 ]]
            else
                read -r own unrelated < <(python3 -c 'import json,sys;d=json.load(open(sys.argv[1]));print(int(d["own"]["relation"]),int(d["unrelated"]["relation"]))' "$w/role110-hr-other.json")
                [[ "$own:$unrelated" =~ ^[1-9][0-9]*:[1-9][0-9]*$ ]]
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_hr_case_fence WHERE case_ref='$second' AND resource_kind='PROJECT' AND resource_id IN($inquiry,$transferred,$own) AND original_owner=105 AND next_owner=236 AND next_broker=436")" == 3 ]]
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_hr_case_fence WHERE resource_kind='PROJECT' AND resource_id=$unrelated")" == 0 ]]
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current WHERE current_actor=236 AND current_broker=436 AND ((first_inquiry_id IN($inquiry,$transferred) AND relation_version=3) OR (first_inquiry_id=$own AND relation_version=2))")" == 3 ]]
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_current WHERE first_inquiry_id=$unrelated")" == 0 ]]
                [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_relationship WHERE (first_inquiry_id=$own AND first_actor=105 OR first_inquiry_id=$unrelated AND first_actor=236) AND first_store=881")" == 2 ]]
                echo "CUSTOMER_ROLE110_NATIVE_PHYSICAL_SAME_TWO_CASES_THREE_CURRENT_PROJECTS_ORIGINAL_FIRST_UNRELATED_OK $stage"
            fi
            [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_buyer_project_transfer WHERE first_inquiry_id=$transferred AND request_id='role110-hr-first-independent' AND prior_actor=103 AND next_actor=105 AND prior_version=1 AND resulting_version=2 AND original_store=881")" == 1 ]]
        fi
        echo "CUSTOMER_ROLE18_NATIVE_REAL_HR_CURRENT_INQUIRY_HANDLER_AND_IMMUTABLE_FIRST_PROJECT_FULL_SOURCE_OK $stage"
    fi
    echo "CUSTOMER_ROLE17_NATIVE_REAL_EXACT_PHYSICAL_AND_FIRST_FACT_IMMUTABLE_CURRENT_HR_HANDLER_OK $stage"
}
