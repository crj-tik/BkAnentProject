# 本轮独占初始合成角色避免同一个受限码由两个角色同时有效，不修改原共享 fixture 或实际角色配置。
customer_person15_audit_seed(){
    # 只读当前独占合成库。GatewayAuthProbe 对真实 MySQL 合成角色使用 TP_ 前缀。
    local exact_role members code totals expected exact=true
    exact_role="$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role WHERE id=13
        AND role_code='TP_BROKER' AND active=1 AND deleted=0")"
    members="$(sale_mysql_root bk_auth -e "SELECT CONCAT(COUNT(*),':',COALESCE(SUM(user_id IN (103,105)),0))
        FROM auth_user_role WHERE role_id=13 AND active=1")"
    printf 'CUSTOMER_PERSON15_NATIVE_AUDIT_TP_BROKER13_COUNT=%s MEMBERS_TOTAL_MATCHED=%s\n' "$exact_role" "$members"
    [[ "$exact_role" == 1 && "$members" == 2:2 ]] || exact=false
    for code in customer.identity.attest.own customer.identity.read.own customer.temporary-buyer.verify.own customer.temporary-buyer.read.own; do
        totals="$(sale_mysql_root bk_auth -e "SELECT CONCAT(
            COALESCE(SUM(g.role_id=13 AND g.user_id IN(103,105)),0),':',
            COALESCE(SUM(g.role_id<>13 AND g.user_id IN(103,105)),0),':',
            COALESCE(SUM(g.user_id=104),0))
            FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id
            JOIN auth_role_permission rp ON rp.role_id=r.id JOIN auth_permission p ON p.permission_code=rp.permission_code
            WHERE g.user_id IN(103,104,105) AND g.active=1 AND r.active=1 AND r.deleted=0 AND p.active=1
            AND (g.valid_from IS NULL OR g.valid_from<=CURRENT_TIMESTAMP) AND (g.valid_until IS NULL OR g.valid_until>CURRENT_TIMESTAMP)
            AND p.permission_code='$code'")"
        printf 'CUSTOMER_PERSON15_NATIVE_AUDIT_CODE=%s SEED_ROLE13_AB_OTHER_ROLE_AB_FOREIGN=%s\n' "$code" "$totals"
        expected=0:0:0
        if [[ "$code" == customer.identity.attest.own || "$code" == customer.identity.read.own ]]; then expected=2:0:0; fi
        [[ "$totals" == "$expected" ]] || exact=false
    done
    if ! "$exact"; then
        echo CUSTOMER_PERSON15_NATIVE_FIXTURE_READONLY_AUDIT_MISMATCH_NO_ROLE_CHANGE
        return 1
    fi
    echo CUSTOMER_PERSON15_NATIVE_FIXTURE_READONLY_AUDIT_EXACT_OK
}
customer_person15_prepare(){
    [[ -f "$w/customer-identity13-isolated" && "$mode" == --source-only ]]
    customer_person15_audit_seed || return 1
    if [[ "${BK_CUSTOMER_PERSON15_FIXTURE_AUDIT_ONLY:-0}" == 1 ]]; then
        # Audit-only 不应用任何角色变更，也不启动任何服务。
        exit 0
    fi
    # GatewayAuthProbe 的通用签约夹具预授 attest.own；本原生 customer-identity-updates 又预授 read.own。
    # 两个合成重复码只在此 fresh 夹具去除；后续真实 Auth API 专门授权、撤权。
    local grant_count members before_effective other_grants
    grant_count="$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role r JOIN auth_role_permission rp ON rp.role_id=r.id
        WHERE r.id=13 AND r.role_code='TP_BROKER' AND r.active=1 AND r.deleted=0
        AND rp.permission_code IN ('customer.identity.attest.own','customer.identity.read.own')")"
    printf 'CUSTOMER_PERSON15_NATIVE_SEED_ROLE13_EXACT_DUPLICATE_GRANTS=%s\n' "$grant_count"
    [[ "$grant_count" == 2 ]] || return 1
    members="$(sale_mysql_root bk_auth -e "SELECT CONCAT(COUNT(*),':',COALESCE(SUM(user_id IN (103,105)),0))
        FROM auth_user_role WHERE role_id=13 AND active=1")"
    printf 'CUSTOMER_PERSON15_NATIVE_SEED_ROLE13_TOTAL_MATCHED_MEMBERS=%s\n' "$members"
    [[ "$members" == 2:2 ]] || return 1
    before_effective="$(customer_person15_effective_fixture_grants)"
    printf 'CUSTOMER_PERSON15_NATIVE_SEED_EFFECTIVE_RELEVANT_GRANTS=%s\n' "$before_effective"
    [[ "$before_effective" == 4 ]] || return 1
    other_grants="$(sale_mysql_root bk_auth -e "SELECT role_id,permission_code FROM auth_role_permission
        WHERE NOT(role_id=13 AND permission_code IN ('customer.identity.attest.own','customer.identity.read.own'))
        ORDER BY role_id,permission_code" | sha256sum | cut -d' ' -f1)"
    sale_mysql_root bk_auth -e "DELETE FROM auth_role_permission WHERE role_id=13
        AND permission_code IN ('customer.identity.attest.own','customer.identity.read.own')" >/dev/null
    if [[ "$other_grants" != "$(sale_mysql_root bk_auth -e "SELECT role_id,permission_code FROM auth_role_permission
        ORDER BY role_id,permission_code" | sha256sum | cut -d' ' -f1)" ]]; then
        echo CUSTOMER_PERSON15_NATIVE_SEED_OTHER_ROLE_GRANT_DIGEST_MISMATCH
        return 1
    fi
    echo CUSTOMER_PERSON15_NATIVE_SEED_OTHER_ROLE_GRANTS_EXACT_UNCHANGED_OK
    customer_person15_assert_no_effective_fixture_grants
    echo CUSTOMER_PERSON15_NATIVE_FRESH_EXACT_REDUNDANT_SYNTHETIC_ATTEST_GRANT_REMOVED_OTHERS_UNCHANGED_OK
}
customer_person15_effective_fixture_grants(){
    sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id
        JOIN auth_role_permission rp ON rp.role_id=r.id JOIN auth_permission p ON p.permission_code=rp.permission_code
        WHERE g.user_id IN (103,104,105) AND g.active=1 AND r.active=1 AND r.deleted=0 AND p.active=1
        AND p.permission_code IN ('customer.identity.attest.own','customer.identity.read.own',
        'customer.temporary-buyer.verify.own','customer.temporary-buyer.read.own')"
}
customer_person15_assert_no_effective_fixture_grants(){
    local remaining
    remaining="$(customer_person15_effective_fixture_grants)"
    printf 'CUSTOMER_PERSON15_NATIVE_REMAINING_EFFECTIVE_RELEVANT_GRANTS=%s\n' "$remaining"
    [[ "$remaining" == 0 ]] || return 1
}
customer_person15_verify(){
    [[ -f "$w/customer-identity13-isolated" && "${#app_names[@]}" == 4 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-person-registration.sql")" == 1 ]]
    local last_profile
    last_profile="$(sale_mysql_root bk_customer -e 'SELECT MAX(id) FROM customer_profile')"
    [[ "$last_profile" =~ ^[1-9][0-9]{0,17}$ ]]
    original_person15_history(){
        sale_mysql_root bk_customer -e "SELECT * FROM customer_profile WHERE id<=$last_profile ORDER BY id;
            SELECT * FROM customer_profile_role WHERE profile_id<=$last_profile ORDER BY profile_id,role_code;
            SELECT * FROM customer_profile_creation_origin WHERE profile_id<=$last_profile ORDER BY profile_id;
            SELECT * FROM customer_profile_original_store WHERE profile_id<=$last_profile ORDER BY profile_id;
            SELECT * FROM customer_identity_attestation WHERE profile_id<=$last_profile ORDER BY profile_id;
            SELECT * FROM customer_temporary_buyer_link ORDER BY temporary_buyer_ref;
            SELECT * FROM customer_actual_viewing_trip ORDER BY trip_id;
            SELECT * FROM customer_temporary_actual_viewing_trip ORDER BY trip_id;
            SELECT * FROM customer_person p WHERE p.anchor_profile_id<=$last_profile ORDER BY p.anchor_profile_id;
            SELECT * FROM customer_person_source WHERE profile_id<=$last_profile ORDER BY profile_id;
            SELECT * FROM customer_person_identity WHERE canonical_profile_id<=$last_profile ORDER BY canonical_profile_id" | sha256sum | cut -d' ' -f1
    }
    original_person15_history > "$w/person15-history-before"
    printf 'DISPOSABLE_CUSTOMER_PERSON15\n' > "$w/customer-person15-isolated"
    python3 "$p/packaged-customer-person15-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    customer_person15_assert_no_effective_fixture_grants
    echo CUSTOMER_PERSON15_NATIVE_PHYSICAL_ACTUAL_EFFECTIVE_REGISTRATION_GRANTS_WITHDRAWN_OK | tee -a "$logs/result.log"
    diff -q "$w/person15-history-before" <(original_person15_history)
    local owner buyer winner loser foreign distinct unknown a_temp b_temp
    read -r owner buyer winner loser foreign distinct unknown a_temp b_temp < <(python3 -c 'import json,sys; w=json.load(open(sys.argv[1])); print(*(w[k] for k in ("owner","buyer","winner","loser","foreign","distinct","unknown","aTemp","bTemp")))' "$w/customer-person15-witness.json")
    local n; for n in "$owner" "$buyer" "$winner" "$loser" "$foreign" "$distinct" "$unknown"; do [[ "$n" =~ ^[1-9][0-9]{0,17}$ ]]; done
    for n in "$a_temp" "$b_temp"; do [[ "$n" =~ ^[a-f0-9-]{36}$ ]]; done
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_identity_attestation WHERE profile_id IN ($owner,$buyer)")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_identity i JOIN customer_identity_attestation a ON a.profile_id=i.canonical_profile_id
        AND a.attestation_id=i.current_attestation_id WHERE i.canonical_profile_id=$winner")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT provisional_person_id),':',COUNT(DISTINCT person_id))
        FROM customer_person_source WHERE profile_id IN ($owner,$buyer)")" == 2:2:1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_source s JOIN customer_person_identity i ON i.person_id=s.person_id
        AND i.canonical_profile_id=$winner AND s.archive_attestation_id=i.current_attestation_id
        JOIN customer_profile p ON p.id=s.profile_id AND p.owner_user_id=s.archived_by_user_id
        WHERE s.profile_id=$loser AND s.archived_ms IS NOT NULL")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_source WHERE profile_id IN ($foreign,$distinct,$unknown)
        AND person_id=provisional_person_id AND archived_ms IS NULL")" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_role WHERE
        (profile_id=$owner AND role_code='OWNER' AND owner_user_id=103 AND broker_id=401 AND role_version=1)
        OR (profile_id=$buyer AND role_code='CUSTOMER' AND owner_user_id=105 AND role_version=1)")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id IN ($owner,$buyer) AND company_id=50 AND store_org_id=881")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_registration_receipt WHERE result_state='IDENTITY_ARCHIVED' AND source_profile_id=$loser")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_registration_receipt r JOIN customer_temporary_buyer_owner o ON o.buyer_ref=r.temporary_buyer_ref
        AND o.owner_user_id=r.actor_user_id WHERE r.result_state='TEMPORARY_CONTACT_CHECKED' AND r.temporary_buyer_ref IN ('$a_temp','$b_temp')")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-person-registration.sql")" == 1 ]]
    echo CUSTOMER_PERSON15_NATIVE_PHYSICAL_ONE_CERTIFIED_PERSON_ORIGINAL_OWNERS_STORES_AND_PRIOR_HISTORY_OK | tee -a "$logs/result.log"
}
