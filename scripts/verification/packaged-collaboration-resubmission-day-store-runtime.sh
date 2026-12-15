# 唯一回环四服务；先真实签署，再由独立审核员作确切退回。
verify_collaboration_resubmission_day_store() {
    dual_stage() { python3 "$p/packaged-collaboration-registration-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    resubmit_stage() { python3 "$p/packaged-collaboration-resubmission-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    office_stage() { python3 "$p/packaged-registration-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    restart_listing() {
        for service in listing gateway; do
            launch_packaged_app "$service"
            wait_frontend_mq_app_rpc "$service"
        done
    }
    unchanged() {
        for table in listing_signing_registration listing_signing_primary_hold listing_signing_collaboration_registration; do
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM $table")" == 3 ]]
        done
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_revision')" == "$1" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_collab_resubmission_day_store_origin')" == "$2" ]]
        for table in listing_signing_approval listing_signing_single_submission_day_store_origin listing_signing_single_resubmission_day_store_origin listing_signing_draft_day_store_origin listing_transfer_submission listing_transfer_completion; do
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM $table")" == 0 ]]
        done
    }
    ledger() {
        sale_mysql_root bk_listing -e 'SELECT CONCAT_WS(":",n.request_id,o.business_date,o.actor_user_id,o.return_revision,o.revision_after,o.attributed_store_business_id,o.current_store_business_id,o.return_id,n.event_id,r.signing_id,h.hold_id,o.prior_revision,o.collaboration_id,o.proposal_id,o.proposal_version) FROM listing_signing_collab_resubmission_day_store_origin o JOIN listing_signing_registration r ON r.signing_id=o.signing_id AND r.actor_user_id=o.actor_user_id AND r.initial_hold_id=o.hold_id AND r.registered_company_id=o.company_id JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=o.listing_id AND d.broker_id=o.broker_id JOIN listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.hold_id=o.hold_id AND h.listing_id=o.listing_id JOIN listing_signing_revision n ON n.signing_id=o.signing_id AND n.revision_after=o.revision_after AND n.event_id=o.event_id AND n.listing_version=o.listing_version AND n.action="RESUBMIT" AND n.actor_user_id=o.actor_user_id AND LOWER(HEX(n.request_hash))=o.revision_digest AND n.request_id=o.command_id JOIN listing_signing_revision b ON b.signing_id=o.signing_id AND b.revision_after=o.return_revision AND b.event_id=o.return_id AND b.action="RETURN" AND b.actor_user_id=106 AND LOWER(HEX(b.request_hash))=o.return_digest JOIN listing_signing_collaboration_registration link ON link.signing_id=o.signing_id AND link.collaboration_id=o.collaboration_id
        JOIN listing_signing_collaboration invite ON invite.collaboration_id=link.collaboration_id AND invite.seller_user_id=o.actor_user_id AND invite.seller_broker_id=o.broker_id
        JOIN listing_signing_collaboration_correction p ON p.proposal_id=o.proposal_id AND p.signing_id=o.signing_id AND p.base_registration_revision=o.return_revision AND p.return_event_id=o.return_id AND p.proposal_version=o.proposal_version
        JOIN listing_signing_collaboration_correction_confirm bc ON bc.proposal_id=o.proposal_id AND bc.side="BUYER" AND bc.actor_user_id=invite.buyer_user_id AND bc.snapshot_hash=o.proposal_digest
        JOIN listing_signing_collaboration_correction_confirm sc ON sc.proposal_id=o.proposal_id AND sc.side="SELLER" AND sc.actor_user_id=o.actor_user_id AND sc.snapshot_hash=o.proposal_digest
        LEFT JOIN listing_signing_revision old ON old.signing_id=o.signing_id AND old.revision_after=o.prior_revision AND old.action="RESUBMIT" AND old.actor_user_id=o.actor_user_id WHERE (o.prior_revision=1 AND o.prior_listing_version=d.listing_version AND LOWER(HEX(r.request_hash))=o.prior_digest OR o.prior_revision>1 AND old.listing_version=o.prior_listing_version AND LOWER(HEX(old.request_hash))=o.prior_digest) ORDER BY n.request_id'
    }
    inventory_setup() {
        local classdir="$w/returned-signing-inventory"
        mkdir "$classdir"
        inventory_pass="$(openssl rand -hex 24)"
        sale_mysql_root bk_listing <<SQL
CREATE USER 'signed_inventory_reader'@'127.0.0.1' IDENTIFIED BY '$inventory_pass';
GRANT SELECT ON bk_listing.* TO 'signed_inventory_reader'@'127.0.0.1';
SQL
        inventory_cp="$classdir:$root/listing-master-service/target/classes:$cp"
        "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$inventory_cp" -d "$classdir" "$p/fixtures/PackagedReturnedSigningInventory.java"
    }
    inventory_probe() {
        local refs
        refs="$(python3 - "$w/actual-collab-day-fixtures.json" "$2" <<'PY'
import json
import sys
with open(sys.argv[1], encoding="utf-8") as file:
    cases = json.load(file)
if sys.argv[2] == "2":
    print(",".join(cases[key]["cycles"][key]["return"]["eventId"] for key in ("same", "legacy")))
else:
    print(cases["same"]["inventoryReturn"])
PY
)"
        BK_SIGNING_INVENTORY_DB_PASSWORD="$inventory_pass" "$java_bin" -cp "$inventory_cp" \
            com.bkanent.listing.source.PackagedReturnedSigningInventory "$mysql_port" "$1" "$refs" "$2" | tee -a "$logs/result.log"
    }
    sale_mysql_root bk_auth <<'SQL'
DELETE FROM auth_org_membership WHERE user_id IN (103,105);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
    (881,'DAY_STORE_A','合成原店','STORE',50,1881),(882,'DAY_STORE_B','合成新店','STORE',50,1882);
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 13,p.permission_code FROM auth_permission p WHERE p.permission_code IN
    ('listing.signing.write.own','listing.signing.precheck.own','customer.signing.identity.own','customer.identity.attest.own','customer.identity.read.own')
    AND NOT EXISTS (SELECT 1 FROM auth_role_permission r WHERE r.role_id=13 AND r.permission_code=p.permission_code);
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 13,p.permission_code FROM auth_permission p WHERE p.permission_code IN
    ('listing.signing.collaboration.correction.prepare.own','listing.signing.collaboration.correction.read.own',
     'listing.signing.collaboration.correction.confirm.own','listing.signing.collaboration.correction.resubmit.own')
    AND NOT EXISTS (SELECT 1 FROM auth_role_permission r WHERE r.role_id=13 AND r.permission_code=p.permission_code);
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 15,permission_code FROM auth_permission WHERE permission_code='listing.signing.return'
    AND NOT EXISTS (SELECT 1 FROM auth_role_permission WHERE role_id=15 AND permission_code='listing.signing.return');
SQL
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted) VALUES
    (70005,'OWNER','隔离新店合成业主','00000000005',403,105,0),
    (70006,'CUSTOMER','合成次日买方','00000000006',401,103,0),
    (70007,'CUSTOMER','合成历史买方','00000000007',403,105,0),
    (70008,'OWNER','合成历史业主','00000000008',401,103,0);
SQL
    local fixture="$w/transfer-auth-fixture"
    mkdir "$fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/lib/BOOT-INF/classes:$cp" -d "$fixture" "$p/fixtures/PackagedRegistrationDayDirectory.java"
    "${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin" -cp "$fixture:$w/lib/BOOT-INF/classes:$cp" \
        com.bkanent.auth.authorization.PackagedRegistrationDayDirectory "$db" | tee -a "$logs/result.log"
    local day expected
    day="$(TZ=Asia/Shanghai date +%F)"
    office_stage open
    stop_packaged_apps gateway listing
    sed -i '/^  collaboration-registration-day-store:/,+1 s/enabled: false/enabled: true/' "$w/listing.yml"
    restart_listing
    dual_stage prepare
    dual_stage legacy
    dual_stage same
    dual_stage next
    resubmit_stage setup
    if [[ "${BK_RETURNED_SIGNING_INVENTORY_PROBE:-0}" == 1 ]]; then
        inventory_setup
        inventory_probe INITIAL 2
    fi
    unchanged 3 0
    resubmit_stage legacy
    unchanged 4 0
    office_stage move

    stop_packaged_apps gateway listing
    sed -i '/^  collaboration-resubmission-day-store:/,+1 s/enabled: false/enabled: true/' "$w/listing.yml"
    cp "$w/listing.yml" "$w/listing-dual-resubmit-enabled.yml"
    sed -i 's/auth-key-id: listing-dual-resubmit-rehearsal/auth-key-id: listing-dual-registration-rehearsal/;s,/listing-dual-resubmit.pem,/listing-dual-registration.pem,' "$w/listing.yml"
    restart_listing
    resubmit_stage old-purpose
    unchanged 4 0
    stop_packaged_apps gateway listing
    mv "$w/listing-dual-resubmit-enabled.yml" "$w/listing.yml"
    restart_listing
    resubmit_stage legacy-replay
    resubmit_stage buyer
    resubmit_stage wrong-version
    unchanged 4 0
    resubmit_stage same
    resubmit_stage next
    resubmit_stage same-replay
    resubmit_stage changed
    unchanged 6 2
    resubmit_stage return-again
    resubmit_stage same-again
    unchanged 8 3
    resubmit_stage stale-after-repeat
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_collaboration_correction')" == 5 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm')" == 9 ]]
    expected="$(python3 - "$w/actual-collab-day-fixtures.json" "$day" <<'PY'
import json
import sys
with open(sys.argv[1], encoding="utf-8") as file:
    data = json.load(file)
for key, cycle, actor, store in (("next", "next", 105, 1882), ("same", "same", 103, 1881), ("same", "same-again", 103, 1881)):
    item = data[key]["cycles"][cycle]
    returned, receipt = item["return"], item["receipt"]
    print(":".join(map(str, (item["command"]["requestId"], sys.argv[2], actor,
                             returned["registrationRevision"], receipt["registrationRevision"], store, 1882,
                             returned["eventId"], receipt["eventId"], receipt["signingId"], receipt["holdId"],
                             int(returned["registrationRevision"])-1, data[key]["base"],
                             item["proposal"]["proposalId"], item["proposal"]["proposalVersion"]))))
PY
)"
    [[ "$(ledger)" == "$expected" ]]
    stop_packaged_apps
    restart_sale_mysql
    [[ "$(ledger)" == "$expected" ]]
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    resubmit_stage cold-next
    resubmit_stage cold-latest
    resubmit_stage legacy-replay
    unchanged 8 3
    [[ "$(ledger)" == "$expected" ]]
    if [[ "${BK_RETURNED_SIGNING_INVENTORY_PROBE:-0}" == 1 ]]; then
        resubmit_stage inventory-return
        inventory_probe RESUBMITTED 6
        stop_packaged_apps
        restart_sale_mysql
        inventory_probe COLD 6
    fi
    echo DUAL_SIGNING_RESUBMISSION_DAY_TRUE_DUBBO_2390_COLD_NO_APPROVAL_OK | tee -a "$logs/result.log"
}
