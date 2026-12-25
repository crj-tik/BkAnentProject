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
    echo "CUSTOMER_ROLE17_NATIVE_REAL_EXACT_PHYSICAL_AND_FIRST_FACT_IMMUTABLE_CURRENT_HR_HANDLER_OK $stage"
}
