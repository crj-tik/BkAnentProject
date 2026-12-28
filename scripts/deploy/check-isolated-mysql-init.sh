#!/usr/bin/env bash
# Only the ephemeral test project is started, verified, and removed.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"
command -v openssl >/dev/null
docker compose version >/dev/null
nonce="$(openssl rand -hex 12)"
baseline="${1:-}"
if [ "$#" -gt 1 ] || { [ -n "$baseline" ] && [[ ! "$baseline" =~ ^[a-f0-9]{40}$ ]]; }; then
    echo 'Optional argument must be the exact historical commit SHA' >&2
    exit 64
fi
legacy=''
compose=(docker compose --project-name "bk-initcheck-${nonce}")
manifest=docker/mysql/init-manifest.tsv
if [ -n "$baseline" ]; then
    legacy="$(mktemp -d)"
    # This is only test data staged from a committed baseline, never a copy of a live database.
    trap 'rm -rf -- "$legacy"' EXIT
    git archive "$baseline" docker/mysql sql scripts/deploy/run-init-manifest.sh | tar -x -C "$legacy"
    cp docker/mysql/compose.init-check.yml "$legacy/docker/mysql/compose.init-check.yml"
    cat >"$legacy/docker/mysql/candidate.yml" <<'YAML'
services:
  mysql:
    volumes:
      - type: bind
        source: ${BK_INITCHECK_CURRENT_DIRECTORY:?Required candidate checkout}
        target: /opt/bk-candidate
        read_only: true
YAML
    export BK_INITCHECK_CURRENT_DIRECTORY="$root"
    compose+=(--file "$legacy/docker/mysql/compose.init-check.yml" --file "$legacy/docker/mysql/candidate.yml")
    manifest="$legacy/docker/mysql/init-manifest.tsv"
else
    compose+=(--file docker/mysql/compose.init-check.yml)
fi
export MYSQL_ROOT_PASSWORD="$(openssl rand -hex 32)"
export PLATFORM_OPERATIONS_DB_PASSWORD="$(openssl rand -hex 32)"
export PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD="$(openssl rand -hex 32)"
cleanup() {
    status=$?
    trap - EXIT
    if [ "$status" -ne 0 ]; then
        # Init errors can display transformed credentials from SQL. Print only migration status markers.
        "${compose[@]}" logs --no-color mysql 2>/dev/null | grep -E 'Verified |Schema verification failed:|credentials must be set.*migration 700' | tail -35 >&2 || true
    fi
    "${compose[@]}" down --volumes >/dev/null || status=1
    if [ -n "$legacy" ]; then rm -rf -- "$legacy" || status=1; fi
    exit "$status"
}
trap cleanup EXIT
"${compose[@]}" up --wait --wait-timeout 540 >/dev/null
# The official entrypoint runs the manifest only during first initialization. Clean health must follow
# that run; compare every expected ledger marker before restarting (not just the health response).
manifest_ids() { awk -F'\t' '$1 ~ /^[0-9]+$/ {print $3}' "$1" | LC_ALL=C sort; }
expected="$(manifest_ids "$manifest")"
actual="$("${compose[@]}" logs --no-color mysql |
    sed -nE 's/^.*[|] Verified (retired migration |previously applied )?([a-z0-9-]+)[[:space:]]*$/\2/p' |
    LC_ALL=C sort)"
if [ -z "$expected" ] || [ "$actual" != "$expected" ]; then
    echo 'Fresh initialization did not verify the entire manifest' >&2
    diff -u <(printf '%s\n' "$expected") <(printf '%s\n' "$actual") >&2 || true
    exit 1
fi
# Both modes run probes against this disposable Compose project, never the host socket.
isolated_mysql() {
    "${compose[@]}" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --batch --skip-column-names'
}
init_root=/opt/bk-init
if [ -n "$baseline" ]; then
    # Insert and read only one synthetic draft revision in the already isolated old volume.
    isolated_mysql <<'SQL'
INSERT INTO bk_marketing.marketing_workflow_draft (content_id,owner_user_id,current_revision)
VALUES ('mwd-12345678-01f1-4a11-b123-000000000009',77,1);
INSERT INTO bk_marketing.marketing_workflow_draft_revision
    (content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at)
VALUES ('mwd-12345678-01f1-4a11-b123-000000000009',1,REPEAT('a',64),
    '{"body":"synthetic legacy sample"}','{"listingId":"101","askingPriceYuan":"3200000.01"}','2026-12-03 06:00:00.123456');
SQL
    read_history() {
        isolated_mysql <<'SQL'
SELECT d.content_id,d.owner_user_id,d.current_revision,r.content_hash,r.draft_json,r.listing_snapshot_json,r.created_at
  FROM bk_marketing.marketing_workflow_draft d JOIN bk_marketing.marketing_workflow_draft_revision r
    ON r.content_id=d.content_id AND r.revision_no=d.current_revision
  WHERE d.content_id='mwd-12345678-01f1-4a11-b123-000000000009';
SELECT migration_id,file_sha256,check_sha256,applied_at FROM bk_marketing.bk_schema_migration
  WHERE migration_id='marketing-workflow-drafts-20261203-v1';
SQL
    }
    before="$(read_history)"
    if [ "$(wc -l <<<"$before" | tr -d ' ')" != 2 ] || [[ "$before" != *'synthetic legacy sample'* ]]; then
        echo 'Historical fixture and baseline migration receipt must both exist before upgrade' >&2
        exit 1
    fi
    init_root=/opt/bk-candidate
    candidate="$(manifest_ids docker/mysql/init-manifest.tsv)"
    delta="$(comm -13 <(printf '%s\n' "$expected") <(printf '%s\n' "$candidate"))"
    if [ -z "$delta" ] || [ -n "$(comm -23 <(printf '%s\n' "$expected") <(printf '%s\n' "$candidate"))" ]; then
        echo 'Candidate must add migrations without dropping historical versions' >&2
        exit 1
    fi
    out="$("${compose[@]}" exec -T mysql env BK_INIT_ROOT="$init_root" bash "$init_root/scripts/deploy/run-init-manifest.sh" --mode upgrade 2>/dev/null)"
    applied="$(sed -nE 's/^Verified ([a-z0-9-]+)$/\1/p' <<<"$out" | LC_ALL=C sort)"
    if [ "$applied" != "$delta" ] || [ "$(read_history)" != "$before" ]; then
        echo 'Upgrade did not apply exactly the new versions or changed historical records' >&2
        exit 1
    fi
    printf 'Verified upgrade from %s: %s new migrations and exact historical readback.\n' "${baseline:0:12}" "$(wc -l <<<"$delta" | tr -d ' ')"
    expected="$candidate"
fi
# 只在临时卷中写入代表旧外发、新入队和未知结果的合成账本；Broker 和发布执行入口不参与此 SQL 探针。
read_mq_cutover() {
    isolated_mysql <<'SQL'
SELECT a.task_id,a.attempt_id,a.message_id,a.receipt_id,a.platform,a.status,COALESCE(a.external_id,'-'),
       a.attempt_version,a.recorded_at,r.command_hash,SHA2(CAST(r.result_json AS CHAR),256)
FROM bk_marketing.marketing_publication_delivery_attempt a
JOIN bk_marketing.marketing_publication_workflow_receipt r ON r.task_id=a.task_id AND r.message_id=a.message_id
WHERE a.task_id IN ('mq-cutover-old','mq-cutover-acked','mq-cutover-unknown')
ORDER BY a.task_id;
SQL
}

mq_cutover=''
if grep -Fxq 'marketing-publication-mq-20261211-v1' <<<"$expected"; then
    isolated_mysql <<'SQL'
USE bk_marketing;
START TRANSACTION;
INSERT INTO marketing_publication_workflow (task_id,actor_user_id,department_id,run_id,session_id,stage)
VALUES ('mq-cutover-old',77,8,'mq-cutover-run-old','mq-cutover-session','DONE'),
       ('mq-cutover-acked',77,8,'mq-cutover-run-acked','mq-cutover-session','DONE'),
       ('mq-cutover-unknown',77,8,'mq-cutover-run-unknown','mq-cutover-session','DONE');
INSERT INTO marketing_publication_delivery_attempt
    (attempt_id,receipt_id,task_id,message_id,actor_user_id,department_id,account_id,binding_version,
     platform,plan_id,plan_version,snapshot_hash,content_id,content_revision,content_hash,
     status,attempt_version,lease_expires_at,external_id,recorded_at)
VALUES ('00000000-1111-4000-8000-000000000001','00000000-2222-4000-8000-000000000001','mq-cutover-old','mq-cutover-confirm-old',
     77,8,7,1,'XIAOHONGSHU','mq-cutover-plan-old',1,REPEAT('a',64),'mwd-cutover-old',1,REPEAT('b',64),
     'SUCCEEDED',3,CURRENT_TIMESTAMP(6),'fixture-cutover-post',CURRENT_TIMESTAMP(6)),
    ('00000000-1111-4000-8000-000000000002','00000000-2222-4000-8000-000000000002','mq-cutover-acked','mq-cutover-confirm-acked',
     77,8,7,1,'PUBLICATION_MQ','mq-cutover-plan-acked',1,REPEAT('a',64),'mwd-cutover-acked',1,REPEAT('b',64),
     'ENQUEUED',3,CURRENT_TIMESTAMP(6),NULL,CURRENT_TIMESTAMP(6)),
    ('00000000-1111-4000-8000-000000000003','00000000-2222-4000-8000-000000000003','mq-cutover-unknown','mq-cutover-confirm-unknown',
     77,8,7,1,'PUBLICATION_MQ','mq-cutover-plan-unknown',1,REPEAT('a',64),'mwd-cutover-unknown',1,REPEAT('b',64),
     'OUTCOME_UNKNOWN',3,CURRENT_TIMESTAMP(6),NULL,CURRENT_TIMESTAMP(6));
INSERT INTO marketing_publication_workflow_receipt (task_id,message_id,command_hash,result_json)
SELECT task_id,message_id,REPEAT('c',64),
  CASE WHEN status='OUTCOME_UNKNOWN' THEN JSON_OBJECT('code','PUBLICATION_QUEUE_OUTCOME_UNKNOWN','diagnosticId',attempt_id)
       WHEN platform='PUBLICATION_MQ' THEN JSON_OBJECT('receiptId',receipt_id,'queueMessageKey',attempt_id,'status',status)
       ELSE JSON_OBJECT('receiptId',receipt_id,'externalPublishId',external_id,'status',status) END
FROM marketing_publication_delivery_attempt
WHERE task_id IN ('mq-cutover-old','mq-cutover-acked','mq-cutover-unknown');
COMMIT;
SQL
    mq_cutover="$(read_mq_cutover)"
    if [ "$(wc -l <<<"$mq_cutover" | tr -d ' ')" != 3 ] \
        || ! grep -Fq $'PUBLICATION_MQ\tENQUEUED\t-\t3' <<<"$mq_cutover" \
        || ! grep -Fq $'PUBLICATION_MQ\tOUTCOME_UNKNOWN\t-\t3' <<<"$mq_cutover" \
        || ! grep -Fq $'XIAOHONGSHU\tSUCCEEDED\tfixture-cutover-post\t3' <<<"$mq_cutover"; then
        echo 'MQ cutover fixtures must include distinct broker and legacy statuses' >&2
        exit 1
    fi
fi
"${compose[@]}" restart mysql >/dev/null
"${compose[@]}" up --wait --wait-timeout 120 >/dev/null
# Do not use --container here: the managed runner reserves that route for the dev project.
# Execute against the disposable container socket only. A new "Verified <id>" indicates a replay.
verified="$("${compose[@]}" exec -T mysql env BK_INIT_ROOT="$init_root" bash "$init_root/scripts/deploy/run-init-manifest.sh" --mode fresh 2>/dev/null)"
persisted="$(sed -nE 's/^Verified (retired migration |previously applied )([a-z0-9-]+)$/\2/p' <<<"$verified" | LC_ALL=C sort)"
if [ "$persisted" != "$expected" ]; then
    echo 'MySQL restart did not retain the complete migration ledger' >&2
    diff -u <(printf '%s\n' "$expected") <(printf '%s\n' "$persisted") >&2 || true
    exit 1
fi
if [ -n "$mq_cutover" ]; then
    if [ "$(read_mq_cutover)" != "$mq_cutover" ]; then
        echo 'MySQL restart changed an original MQ or legacy attempt, message key, or receipt' >&2
        exit 1
    fi
    printf '%s\n' 'Verified exact historical publication, enqueued and unknown receipts after MySQL restart.'
fi
if [ -n "$baseline" ] && [ "$(read_history)" != "$before" ]; then
    echo 'MySQL restart changed the migrated historical records' >&2
    exit 1
fi
if [ -n "$baseline" ] && grep -Fxq 'customer-identity-revision-20261209-v1' <<<"$expected"; then
    # This transaction runs only against the disposable container and leaves no profile behind.
    revisions="$(isolated_mysql <<'SQL'
START TRANSACTION;
INSERT INTO bk_customer.customer_profile(profile_type,name,mobile)
VALUES ('CUSTOMER','Synthetic identity revision fixture','000');
SET @synthetic_profile = LAST_INSERT_ID();
SELECT identity_revision FROM bk_customer.customer_profile WHERE id=@synthetic_profile;
UPDATE bk_customer.customer_profile SET preferred_area='synthetic district' WHERE id=@synthetic_profile;
SELECT identity_revision FROM bk_customer.customer_profile WHERE id=@synthetic_profile;
UPDATE bk_customer.customer_profile SET profile_type='OWNER',identity_revision=0 WHERE id=@synthetic_profile;
SELECT identity_revision FROM bk_customer.customer_profile WHERE id=@synthetic_profile;
UPDATE bk_customer.customer_profile SET profile_type='CUSTOMER',identity_revision=0 WHERE id=@synthetic_profile;
SELECT identity_revision FROM bk_customer.customer_profile WHERE id=@synthetic_profile;
ROLLBACK;
SQL
)"
    if [ "$revisions" != "$(printf '0\n0\n1\n2')" ]; then
        echo 'Identity revision did not preserve the role-change history' >&2
        exit 1
    fi
    printf '%s\n' 'Verified MySQL identity revision: ordinary edits unchanged, changed-and-restored role advances twice.'
fi
if [ -n "$baseline" ] && grep -Fxq 'listing-primary-signing-20261209-v1' <<<"$expected"; then
    # Assert the actual MySQL uniqueness boundary with two distinct synthetic buyers, then roll back.
    cancel_probe=false
    if grep -Fxq 'listing-signing-cancellation-20261209-v1' <<<"$expected"; then
        cancel_probe=true
    fi
    revision_probe=false
    if grep -Fxq 'listing-signing-revision-20261209-v1' <<<"$expected"; then
        revision_probe=true
    fi
    prospect_probe=false
    if grep -Fxq 'listing-signing-review-read-authorization-20261209-v1' <<<"$expected"; then
        prospect_probe=true
    fi
    appointment_probe=false
    if grep -Fxq 'listing-viewing-appointment-20261209-v1' <<<"$expected"; then
        appointment_probe=true
    fi
    approval_probe=false
    if grep -Fxq 'listing-signing-approval-20261209-v1' <<<"$expected"; then
        approval_probe=true
    fi
    transfer_probe=false
    if grep -Fxq 'listing-transfer-submission-20261209-v1' <<<"$expected"; then
        transfer_probe=true
    fi
    completion_probe=false
    if grep -Fxq 'listing-transfer-completion-20261209-v1' <<<"$expected"; then
        completion_probe=true
    fi
    return_probe=false
    if $completion_probe && grep -Fxq 'listing-transfer-return-authorization-20261210-v1' <<<"$expected"; then
        return_probe=true
    fi
    termination_probe=false
    if $approval_probe && grep -Fxq 'listing-transfer-termination-authorization-20261210-v1' <<<"$expected"; then
        termination_probe=true
    fi
    primary_slot="$(
    {
        cat <<'SQL'
START TRANSACTION;
INSERT INTO bk_listing.listing_info(title,address,layout,area,total_price,status,version,owner_customer_id,owner_user_id)
VALUES ('synthetic primary slot','synthetic address','2BR',70,100,'ON_SALE',1,901,123);
SET @slot_listing = LAST_INSERT_ID();
INSERT INTO bk_listing.listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
    actor_user_id,broker_id,request_id,created_ms) VALUES
    ('00000000-0000-4000-8000-000000000001',@slot_listing,1,501,901,123,41,'synthetic-draft-a',1),
    ('00000000-0000-4000-8000-000000000002',@slot_listing,1,502,901,123,41,'synthetic-draft-b',1);
INSERT INTO bk_listing.listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,
    signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
    seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision)
SELECT CONCAT('00000000-0000-4000-8100-',RIGHT(draft_id,12)),draft_id,CONCAT('00000000-0000-4000-8200-',RIGHT(draft_id,12)),
    123,CONCAT('synthetic-submit-',RIGHT(draft_id,1)),UNHEX(REPEAT('a',64)),1,100,'synthetic',
    '00000000-0000-4000-8300-000000000001',0,'00000000-0000-4000-8300-000000000002',0,1,'PENDING_REVIEW',1
FROM bk_listing.listing_signing_draft WHERE listing_id=@slot_listing;
INSERT INTO bk_listing.listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms)
VALUES (@slot_listing,'00000000-0000-4000-8200-000000000001','00000000-0000-4000-8100-000000000001',1);
INSERT IGNORE INTO bk_listing.listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms)
VALUES (@slot_listing,'00000000-0000-4000-8200-000000000002','00000000-0000-4000-8100-000000000002',1);
SELECT ROW_COUNT();
SELECT COUNT(*) FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@slot_listing;
SQL
        if $cancel_probe; then
            cat <<'SQL'
SET @old_signing='00000000-0000-4000-8100-000000000001';
SET @old_hold='00000000-0000-4000-8200-000000000001';
SELECT id INTO @locked_listing FROM bk_listing.listing_info WHERE id=@slot_listing FOR UPDATE;
UPDATE bk_listing.listing_signing_registration SET status='CANCELLED', registration_revision=2
WHERE signing_id=@old_signing AND initial_hold_id=@old_hold AND registration_revision=1 AND status='PENDING_REVIEW'
AND draft_id IN (SELECT draft_id FROM bk_listing.listing_signing_draft WHERE listing_id=@slot_listing);
SELECT ROW_COUNT();
DELETE FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@slot_listing AND signing_id=@old_signing AND hold_id=@old_hold;
SELECT ROW_COUNT();
INSERT INTO bk_listing.listing_signing_cancellation(cancellation_id,listing_id,signing_id,released_hold_id,
    actor_user_id,request_id,request_hash,reason,revision_before,revision_after,cancelled_ms)
VALUES ('00000000-0000-4000-8400-000000000001',@slot_listing,@old_signing,@old_hold,777,'synthetic-cancel',
    UNHEX(REPEAT('b',64)),'synthetic',1,2,2);
INSERT INTO bk_listing.listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms)
VALUES (@slot_listing,'00000000-0000-4000-8200-000000000002','00000000-0000-4000-8100-000000000002',3);
DELETE FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@slot_listing AND signing_id=@old_signing AND hold_id=@old_hold;
SELECT ROW_COUNT();
SELECT COUNT(*) FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@slot_listing
    AND signing_id='00000000-0000-4000-8100-000000000002';
SELECT revision_after FROM bk_listing.listing_signing_cancellation WHERE listing_id=@slot_listing AND signing_id=@old_signing;
SQL
        fi
        if $revision_probe; then
            cat <<'SQL'
SET @revised_signing='00000000-0000-4000-8100-000000000002';
SET @revised_hold='00000000-0000-4000-8200-000000000002';
UPDATE bk_listing.listing_signing_registration SET status='CORRECTION_REQUIRED', registration_revision=2
WHERE signing_id=@revised_signing AND initial_hold_id=@revised_hold AND registration_revision=1 AND status='PENDING_REVIEW'
AND draft_id IN (SELECT draft_id FROM bk_listing.listing_signing_draft WHERE listing_id=@slot_listing)
AND EXISTS (SELECT 1 FROM bk_listing.listing_signing_primary_hold
            WHERE listing_id=@slot_listing AND signing_id=@revised_signing AND hold_id=@revised_hold);
SELECT ROW_COUNT();
INSERT INTO bk_listing.listing_signing_revision(signing_id,revision_after,event_id,listing_id,hold_id,
    actor_user_id,action,request_id,request_hash,reason,recorded_ms)
VALUES (@revised_signing,2,'00000000-0000-4000-8500-000000000002',@slot_listing,@revised_hold,776,
    'RETURN','synthetic-return',UNHEX(REPEAT('c',64)),'synthetic return',4);
UPDATE bk_listing.listing_signing_registration SET status='PENDING_REVIEW', registration_revision=3
WHERE signing_id=@revised_signing AND initial_hold_id=@revised_hold AND registration_revision=2 AND status='CORRECTION_REQUIRED'
AND draft_id IN (SELECT draft_id FROM bk_listing.listing_signing_draft WHERE listing_id=@slot_listing)
AND EXISTS (SELECT 1 FROM bk_listing.listing_signing_primary_hold
            WHERE listing_id=@slot_listing AND signing_id=@revised_signing AND hold_id=@revised_hold);
SELECT ROW_COUNT();
INSERT INTO bk_listing.listing_signing_revision(signing_id,revision_after,event_id,listing_id,hold_id,
    actor_user_id,action,request_id,request_hash,reason,recorded_ms,signed_at_ms,declared_price_yuan,
    declared_evidence,listing_version,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision)
VALUES (@revised_signing,3,'00000000-0000-4000-8500-000000000003',@slot_listing,@revised_hold,123,
    'RESUBMIT','synthetic-resubmit',UNHEX(REPEAT('d',64)),'synthetic resubmit',5,1,101,'revised',1,
    '00000000-0000-4000-8300-000000000001',0,'00000000-0000-4000-8300-000000000002',0);
SELECT COUNT(*) FROM bk_listing.listing_signing_registration
WHERE signing_id=@revised_signing AND registration_revision=3 AND declared_price_yuan=100 AND status='PENDING_REVIEW';
SELECT COUNT(*) FROM bk_listing.listing_signing_revision WHERE signing_id=@revised_signing;
SELECT COUNT(*) FROM bk_listing.listing_signing_primary_hold WHERE signing_id=@revised_signing AND hold_id=@revised_hold;
SQL
        fi
        if $prospect_probe; then
            cat <<'SQL'
SELECT COUNT(*) FROM bk_listing.listing_info
WHERE id=@slot_listing AND status='ON_SALE' AND deleted=0 AND NOT EXISTS (
    SELECT 1 FROM bk_listing.listing_signing_primary_hold h
    JOIN bk_listing.listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
    JOIN bk_listing.listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=h.listing_id
    WHERE h.listing_id=listing_info.id AND r.status='APPROVED'
);
SQL
            if $appointment_probe; then
                cat <<'SQL'
INSERT INTO bk_listing.listing_viewing_appointment(appointment_id,listing_id,listing_version,inquiry_id,buyer_id,
    actor_user_id,broker_id,request_id,request_hash,planned_ms,created_ms,status)
VALUES ('00000000-0000-4000-8600-000000000001',@slot_listing,1,18,501,444,54,'synthetic-appointment',
    UNHEX(REPEAT('e',64)),6,5,'SCHEDULED');
SQL
            fi
            cat <<'SQL'
UPDATE bk_listing.listing_signing_registration SET status='APPROVED'
WHERE signing_id=@revised_signing AND status='PENDING_REVIEW';
SELECT COUNT(*) FROM bk_listing.listing_info
WHERE id=@slot_listing AND status='ON_SALE' AND deleted=0 AND NOT EXISTS (
    SELECT 1 FROM bk_listing.listing_signing_primary_hold h
    JOIN bk_listing.listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
    JOIN bk_listing.listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=h.listing_id
    WHERE h.listing_id=listing_info.id AND r.status='APPROVED'
);
SELECT COUNT(*) FROM bk_listing.listing_info WHERE id=@slot_listing AND status='ON_SALE' AND deleted=0;
SQL
            if $appointment_probe; then
                cat <<'SQL'
INSERT INTO bk_listing.listing_viewing_appointment(appointment_id,listing_id,listing_version,inquiry_id,buyer_id,
    actor_user_id,broker_id,request_id,request_hash,planned_ms,created_ms,status)
SELECT '00000000-0000-4000-8600-000000000002',id,version,18,501,444,54,'synthetic-late-appointment',
    UNHEX(REPEAT('f',64)),8,7,'SCHEDULED'
FROM bk_listing.listing_info WHERE id=@slot_listing AND status='ON_SALE' AND deleted=0 AND NOT EXISTS (
    SELECT 1 FROM bk_listing.listing_signing_primary_hold h
    JOIN bk_listing.listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
    JOIN bk_listing.listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=h.listing_id
    WHERE h.listing_id=listing_info.id AND r.status='APPROVED'
);
SELECT ROW_COUNT();
SELECT COUNT(*) FROM bk_listing.listing_viewing_appointment WHERE listing_id=@slot_listing AND status='SCHEDULED';
SQL
            fi
        fi
        if $approval_probe; then
            cat <<'SQL'
INSERT INTO bk_listing.listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
    request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
SELECT '00000000-0000-4000-8700-000000000001',@slot_listing,signing_id,@revised_hold,775,'synthetic-approval',
    UNHEX(REPEAT('4',64)),3,4,3,1,UNHEX(REPEAT('5',64)),'synthetic decision',10
FROM bk_listing.listing_signing_registration
WHERE signing_id=@revised_signing AND status='APPROVED' AND registration_revision=3;
UPDATE bk_listing.listing_signing_registration SET registration_revision=4 WHERE signing_id=@revised_signing
AND status='APPROVED' AND registration_revision=3;
SELECT COUNT(*) FROM bk_listing.listing_signing_approval a
JOIN bk_listing.listing_signing_registration r ON r.signing_id=a.signing_id AND r.registration_revision=a.revision_after
JOIN bk_listing.listing_signing_primary_hold h ON h.listing_id=a.listing_id AND h.signing_id=a.signing_id AND h.hold_id=a.hold_id
WHERE a.listing_id=@slot_listing AND a.facts_revision=3 AND r.status='APPROVED';
SQL
        fi
        if $termination_probe; then
            cat <<'SQL'
SAVEPOINT before_termination;
INSERT INTO bk_listing.listing_transfer_termination(termination_id,listing_id,signing_id,approval_id,released_hold_id,
    revision_before,revision_after,actor_user_id,request_id,request_hash,reason,terminated_ms)
SELECT UUID(),a.listing_id,a.signing_id,a.approval_id,a.hold_id,a.revision_after,a.revision_after+1,
    774,UUID(),UNHEX(SHA2('synthetic termination',256)),'synthetic termination',14
FROM bk_listing.listing_signing_approval a WHERE a.listing_id=@slot_listing;
UPDATE bk_listing.listing_signing_registration SET status='CANCELLED', registration_revision=5
WHERE signing_id=@revised_signing AND initial_hold_id=@revised_hold AND registration_revision=4 AND status='APPROVED';
DELETE FROM bk_listing.listing_signing_primary_hold
WHERE listing_id=@slot_listing AND signing_id=@revised_signing AND hold_id=@revised_hold;
SET @termination_check=(
    SELECT COUNT(*) FROM bk_listing.listing_transfer_termination t
    JOIN bk_listing.listing_signing_registration r ON r.signing_id=t.signing_id AND r.registration_revision=t.revision_after
    JOIN bk_listing.listing_signing_approval a ON a.approval_id=t.approval_id AND a.hold_id=t.released_hold_id
    WHERE t.listing_id=@slot_listing AND r.status='CANCELLED'
    AND NOT EXISTS (SELECT 1 FROM bk_listing.listing_signing_primary_hold h WHERE h.listing_id=t.listing_id)
);
ROLLBACK TO SAVEPOINT before_termination;
SQL
        fi
        if $transfer_probe; then
            cat <<'SQL'
INSERT INTO bk_listing.listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,
    evidence_revision,actor_user_id,broker_id,request_id,request_hash,content_digest,reported_transfer_ms,evidence_note,revision_reason,submitted_ms)
SELECT CONCAT('00000000-0000-4000-8800-00000000000',v.revision),a.listing_id,a.signing_id,a.approval_id,a.hold_id,a.revision_after,
    v.revision,123,41,CONCAT('synthetic-transfer-',v.revision),UNHEX(REPEAT(v.revision,64)),UNHEX(REPEAT(v.revision+2,64)),
    11,CONCAT('synthetic materials v',v.revision),'synthetic supplementation',12
FROM bk_listing.listing_signing_approval a CROSS JOIN (SELECT 1 AS revision UNION ALL SELECT 2) v WHERE a.listing_id=@slot_listing;
SELECT COUNT(*) FROM bk_listing.listing_transfer_submission WHERE listing_id=@slot_listing AND signing_revision=4;
SELECT COUNT(*) FROM bk_listing.listing_signing_registration r
JOIN bk_listing.listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id
WHERE h.listing_id=@slot_listing AND r.status='APPROVED';
SQL
        fi
        if $return_probe; then
            cat <<'SQL'
INSERT INTO bk_listing.listing_transfer_return(return_id,listing_id,signing_id,submission_id,evidence_revision,
    actor_user_id,request_id,request_hash,reason,returned_ms)
SELECT UUID(),s.listing_id,s.signing_id,s.submission_id,s.evidence_revision,774,UUID(),
    UNHEX(SHA2('synthetic return',256)),'synthetic missing proof',13
FROM bk_listing.listing_transfer_submission s WHERE s.listing_id=@slot_listing AND s.evidence_revision=1;
SQL
        fi
        if $completion_probe; then
            cat <<'SQL'
INSERT INTO bk_listing.listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,signing_revision,
    submission_id,evidence_revision,content_digest,actor_user_id,request_id,request_hash,reason,transferred_ms,confirmed_ms)
SELECT '00000000-0000-4000-8900-000000000001',s.listing_id,s.signing_id,s.approval_id,s.hold_id,s.signing_revision,
    s.submission_id,s.evidence_revision,s.content_digest,774,'synthetic-completion',UNHEX(REPEAT('6',64)),
    'synthetic approved transfer',s.reported_transfer_ms,13
FROM bk_listing.listing_transfer_submission s
WHERE s.listing_id=@slot_listing AND s.evidence_revision=2;
SELECT COUNT(*) FROM bk_listing.listing_transfer_completion c JOIN bk_listing.listing_transfer_submission s
    ON s.submission_id=c.submission_id AND s.evidence_revision=c.evidence_revision AND s.content_digest=c.content_digest
WHERE c.listing_id=@slot_listing AND c.evidence_revision=2 AND c.transferred_ms=11 AND c.confirmed_ms=13;
SELECT COUNT(*) FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@slot_listing AND hold_id=@revised_hold;
SQL
        fi
        if $return_probe; then
            cat <<'SQL'
SET @transfer_return_check = (
    SELECT COUNT(*) FROM bk_listing.listing_transfer_return rr
    JOIN bk_listing.listing_transfer_completion c ON c.listing_id=rr.listing_id AND c.signing_id=rr.signing_id
    JOIN bk_listing.listing_signing_primary_hold h ON h.listing_id=rr.listing_id AND h.signing_id=rr.signing_id
    WHERE rr.listing_id=@slot_listing AND rr.evidence_revision=1 AND c.evidence_revision=2
        AND rr.submission_id<>c.submission_id AND h.hold_id=@revised_hold
);
SQL
        fi
        cat <<'SQL'
ROLLBACK;
SELECT COUNT(*) FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@slot_listing;
SQL
        if $cancel_probe; then
            cat <<'SQL'
SELECT COUNT(*) FROM bk_listing.listing_signing_cancellation WHERE listing_id=@slot_listing;
SQL
        fi
        if $revision_probe; then
            cat <<'SQL'
SELECT COUNT(*) FROM bk_listing.listing_signing_revision WHERE listing_id=@slot_listing;
SQL
        fi
        if $appointment_probe; then
            cat <<'SQL'
SELECT COUNT(*) FROM bk_listing.listing_viewing_appointment WHERE listing_id=@slot_listing;
SQL
        fi
        if $approval_probe; then
            cat <<'SQL'
SELECT COUNT(*) FROM bk_listing.listing_signing_approval WHERE listing_id=@slot_listing;
SQL
        fi
        if $transfer_probe; then
            cat <<'SQL'
SELECT COUNT(*) FROM bk_listing.listing_transfer_submission WHERE listing_id=@slot_listing;
SQL
        fi
        if $completion_probe; then
            cat <<'SQL'
SELECT COUNT(*) FROM bk_listing.listing_transfer_completion WHERE listing_id=@slot_listing;
SQL
        fi
        if $return_probe; then
            cat <<'SQL'
SELECT @transfer_return_check;
SELECT COUNT(*) FROM bk_listing.listing_transfer_return WHERE listing_id=@slot_listing;
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code='listing.transfer.evidence.return';
SQL
        fi
        if $termination_probe; then
            cat <<'SQL'
SELECT @termination_check;
SELECT COUNT(*) FROM bk_listing.listing_transfer_termination WHERE listing_id=@slot_listing;
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code='listing.transfer.terminate';
SQL
        fi
    } | isolated_mysql
)"
    expected_primary_slot="$(printf '0\n1\n0')"
    if $cancel_probe; then
        expected_primary_slot="$(printf '0\n1\n1\n1\n0\n1\n2\n0\n0')"
    fi
    if $revision_probe; then
        expected_primary_slot="$(printf '0\n1\n1\n1\n0\n1\n2\n1\n1\n1\n2\n1\n0\n0\n0')"
    fi
    if $prospect_probe; then
        expected_primary_slot="$(printf '0\n1\n1\n1\n0\n1\n2\n1\n1\n1\n2\n1\n1\n0\n1\n0\n0\n0')"
    fi
    if $appointment_probe; then
        expected_primary_slot="$(printf '0\n1\n1\n1\n0\n1\n2\n1\n1\n1\n2\n1\n1\n0\n1\n0\n1\n0\n0\n0\n0')"
    fi
    if $approval_probe; then
        expected_primary_slot="$(printf '0\n1\n1\n1\n0\n1\n2\n1\n1\n1\n2\n1\n1\n0\n1\n0\n1\n1\n0\n0\n0\n0\n0')"
    fi
    if $transfer_probe; then
        expected_primary_slot="$(printf '0\n1\n1\n1\n0\n1\n2\n1\n1\n1\n2\n1\n1\n0\n1\n0\n1\n1\n2\n1\n0\n0\n0\n0\n0\n0')"
    fi
    if $completion_probe; then
        expected_primary_slot="$(printf '0\n1\n1\n1\n0\n1\n2\n1\n1\n1\n2\n1\n1\n0\n1\n0\n1\n1\n2\n1\n1\n1\n0\n0\n0\n0\n0\n0\n0')"
    fi
    if $return_probe; then
        expected_primary_slot="$expected_primary_slot"$(printf '\n1\n0\n0')
    fi
    if $termination_probe; then
        expected_primary_slot="$expected_primary_slot"$(printf '\n1\n0\n0')
    fi
    if [ "$primary_slot" != "$expected_primary_slot" ]; then
        echo 'MySQL primary signing guard, exact cancellation, or rollback did not hold' >&2
        exit 1
    fi
    if $return_probe; then
        printf '%s\n' 'Verified transfer evidence return, later-version completion, unchanged hold and no default grant.'
    fi
    if $termination_probe; then
        printf '%s\n' 'Verified pre-completion termination keeps approval history, releases the exact hold and grants nothing by default.'
    fi
    printf '%s\n' 'Verified MySQL one primary signing slot across buyers and synthetic rollback.'
    if $cancel_probe; then
        printf '%s\n' 'Verified exact primary signing cancellation protects the later slot and rolls back synthetic writes.'
    fi
    if $revision_probe; then
        printf '%s\n' 'Verified signing return and correction preserve the original declaration and primary slot.'
    fi
    if $prospect_probe; then
        printf '%s\n' 'Verified buyer SQL excludes an approved primary signing without changing ON_SALE truth.'
    fi
    if $appointment_probe; then
        printf '%s\n' 'Verified appointment SQL rejects a late plan while retaining the original scheduled row.'
    fi
    if $approval_probe; then
        printf '%s\n' 'Verified approval receipt binds exact registration, facts revision and retained primary hold.'
    fi
    if $transfer_probe; then
        printf '%s\n' 'Verified transfer evidence revisions do not complete signing or release the active hold.'
    fi
    if $completion_probe; then
        printf '%s\n' 'Verified confirmed transfer binds the exact evidence, reports actual transfer time and retains the hold.'
    fi
fi
if [ -n "$baseline" ] && grep -Fxq 'marketing-trade-draft-20261209-v1' <<<"$expected"; then
    trade_draft="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @trade_draft='mtd-00000000-0000-4000-8000-000000000001';
INSERT INTO bk_marketing.marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
VALUES (@trade_draft,42,'legacy-local','11','SHOWCASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,source_system,
    source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
VALUES (@trade_draft,1,42,'synthetic-sample',UNHEX(REPEAT('a',64)),'legacy-local','11','SHOWCASE','listing-v5',
    CONCAT('signing-approval:',REPEAT('b',64)),'internal','synthetic',UNHEX(REPEAT('c',64)),1);
SELECT actor_user_id INTO @draft_actor FROM bk_marketing.marketing_trade_draft WHERE draft_id=@trade_draft FOR UPDATE;
UPDATE bk_marketing.marketing_trade_draft SET current_revision=2,marketing_use='COMPLETED_CASE'
WHERE draft_id=@trade_draft AND actor_user_id=@draft_actor AND current_revision=1;
INSERT INTO bk_marketing.marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,source_system,
    source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
VALUES (@trade_draft,2,42,'synthetic-case',UNHEX(REPEAT('d',64)),'legacy-local','11','COMPLETED_CASE','listing-v6',
    CONCAT('transfer-completion:',REPEAT('e',64)),'internal','synthetic',UNHEX(REPEAT('f',64)),2);
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_revision WHERE draft_id=@trade_draft AND actor_user_id=42;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_revision WHERE draft_id=@trade_draft AND actor_user_id=43;
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft WHERE content_id=@trade_draft;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft WHERE draft_id=@trade_draft;
SQL
)"
    [ "$trade_draft" = "$(printf '2\n0\n0\n0')" ] || { echo 'Trade draft did not preserve owned revisions independently of v1' >&2; exit 1; }
    printf '%s\n' 'Verified trade draft v2 preserves private revisions independently of legacy draft roots.'
fi
if [ -n "$baseline" ] && grep -Fxq 'marketing-trade-draft-sale-origin-20261209-v1' <<<"$expected"; then
    sale_origin="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @origin='mwd-00000000-0000-4000-8000-000000000010';
SET @converted='mtd-00000000-0000-4000-8000-000000000010';
INSERT INTO bk_marketing.marketing_workflow_draft VALUES (@origin,42,1,'original-review',CURRENT_TIMESTAMP);
INSERT INTO bk_marketing.marketing_workflow_draft_revision
VALUES (@origin,1,REPEAT('a',64),'{"legacy":"private"}','{"listingId":"11"}',CURRENT_TIMESTAMP);
SELECT current_revision INTO @origin_revision FROM bk_marketing.marketing_workflow_draft
WHERE content_id=@origin AND owner_user_id=42 FOR UPDATE;
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@converted,42,'legacy-local','11','SHOWCASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_sale_origin VALUES (@converted,42,@origin,@origin_revision,REPEAT('a',64));
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_sale_origin
WHERE draft_id=@converted AND actor_user_id=42 AND legacy_content_id=@origin AND legacy_revision=1;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_sale_origin WHERE draft_id=@converted AND actor_user_id=43;
SELECT current_revision,active_review_task_id FROM bk_marketing.marketing_workflow_draft WHERE content_id=@origin;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_sale_origin WHERE draft_id=@converted;
SQL
)"
    [ "$sale_origin" = "$(printf '1\n0\n1\toriginal-review\n0')" ] || { echo 'Conversion did not preserve exact private sale lineage' >&2; exit 1; }
    printf '%s\n' 'Verified trade draft conversion preserves exact private sale lineage and original review.'
fi
if [ -n "$baseline" ] && grep -Fxq 'marketing-trade-draft-review-20261209-v1' <<<"$expected"; then
    review_target="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @draft='mtd-00000000-0000-4000-8000-000000000020';
SET @review='mtr-00000000-0000-4000-8000-000000000020';
SET @digest=UNHEX(REPEAT('c',64));
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@draft,42,'legacy-local','11','SHOWCASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,1,42,'original',UNHEX(REPEAT('a',64)),'legacy-local','11','SHOWCASE','listing-v5',
    CONCAT('signing-approval:',REPEAT('b',64)),'internal','synthetic',@digest,1);
SELECT current_revision INTO @revision FROM bk_marketing.marketing_trade_draft
WHERE draft_id=@draft AND actor_user_id=42 FOR UPDATE;
INSERT INTO bk_marketing.marketing_trade_draft_review
VALUES (@review,@draft,@revision,42,'submit',UNHEX(REPEAT('d',64)),@digest,'legacy-local','11','SHOWCASE','listing-v5',
    CONCAT('signing-approval:',REPEAT('b',64)),'ON_SALE',1,2);
UPDATE bk_marketing.marketing_trade_draft SET current_revision=2,marketing_use='COMPLETED_CASE' WHERE draft_id=@draft;
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,2,42,'replacement',UNHEX(REPEAT('d',64)),'legacy-local','11','COMPLETED_CASE','listing-v6',
    CONCAT('transfer-completion:',REPEAT('e',64)),'internal','synthetic',UNHEX(REPEAT('f',64)),3);
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_review
WHERE review_id=@review AND actor_user_id=42 AND revision=1 AND content_digest=@digest AND marketing_use='SHOWCASE';
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_review WHERE draft_id=@draft AND revision=2;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_review WHERE draft_id=@draft AND actor_user_id=43;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_review WHERE review_id=@review;
SQL
)"
    [ "$review_target" = "$(printf '1\n0\n0\n0')" ] || { echo 'Draft review target crossed revisions or owners' >&2; exit 1; }
    printf '%s\n' 'Verified trade draft review freezes the exact owned revision without including its replacement.'
fi
if [ -n "$baseline" ] && grep -Fxq 'marketing-trade-draft-decision-20261209-v1' <<<"$expected"; then
    review_decision="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @draft='mtd-00000000-0000-4000-8000-000000000030';
SET @review='mtr-00000000-0000-4000-8000-000000000030';
SET @decision='mrc-00000000-0000-4000-8000-000000000030';
SET @basis=CONCAT('transfer-completion:',REPEAT('a',64));
SET @digest=UNHEX(REPEAT('b',64));
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@draft,42,'legacy-local','11','COMPLETED_CASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,1,42,'draft',UNHEX(REPEAT('c',64)),'legacy-local','11','COMPLETED_CASE','listing-v5',
    @basis,'internal','synthetic',@digest,1);
INSERT INTO bk_marketing.marketing_trade_draft_review
VALUES (@review,@draft,1,42,'submit',UNHEX(REPEAT('d',64)),@digest,'legacy-local','11','COMPLETED_CASE','listing-v5',
    @basis,'SOLD',1,2);
SELECT current_revision INTO @head FROM bk_marketing.marketing_trade_draft
WHERE draft_id=@draft AND actor_user_id=42 FOR UPDATE;
INSERT INTO bk_marketing.marketing_trade_draft_decision
SELECT @decision,review_id,actor_user_id,'decide',UNHEX(REPEAT('e',64)),'APPROVE_INTERNAL',source_observed_ms,3
FROM bk_marketing.marketing_trade_draft_review WHERE review_id=@review AND draft_id=@draft AND revision=@head AND actor_user_id=42;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_decision d
JOIN bk_marketing.marketing_trade_draft_review r ON d.review_id=r.review_id AND d.actor_user_id=r.actor_user_id
WHERE d.decision_id=@decision AND d.outcome='APPROVE_INTERNAL' AND r.revision=1 AND r.basis_ref=@basis;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_decision WHERE review_id=@review AND actor_user_id=43;
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft_approval WHERE content_id=@draft;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_decision WHERE decision_id=@decision;
SQL
)"
    [ "$review_decision" = "$(printf '1\n0\n0\n0')" ] || { echo 'Internal decision did not bind exact review or leaked to legacy approval' >&2; exit 1; }
    printf '%s\n' 'Verified trade draft internal decision binds the exact immutable review independently of legacy approval.'
fi
if grep -Fxq 'marketing-trade-draft-return-reason-20261210-v1' <<<"$expected"; then
    reason_probe="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @draft='mtd-00000000-0000-4000-8000-000000000081';
SET @old_review='mtr-00000000-0000-4000-8000-000000000081';
SET @new_review='mtr-00000000-0000-4000-8000-000000000082';
SET @old_decision='mrc-00000000-0000-4000-8000-000000000081';
SET @new_decision='mrc-00000000-0000-4000-8000-000000000082';
SET @basis=CONCAT('signing-approval:',REPEAT('a',64));
SET @digest=UNHEX(REPEAT('b',64));
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@draft,42,'legacy-local','11','SHOWCASE',2);
INSERT INTO bk_marketing.marketing_trade_draft_revision VALUES
    (@draft,1,42,'reason-old-draft',@digest,'legacy-local','11','SHOWCASE','listing-v5',@basis,'internal','synthetic',@digest,1),
    (@draft,2,42,'reason-new-draft',@digest,'legacy-local','11','SHOWCASE','listing-v6',@basis,'internal','synthetic',@digest,2);
INSERT INTO bk_marketing.marketing_trade_draft_review VALUES
    (@old_review,@draft,1,42,'reason-old-review',@digest,@digest,'legacy-local','11','SHOWCASE','listing-v5',@basis,'ON_SALE',1,2),
    (@new_review,@draft,2,42,'reason-new-review',@digest,@digest,'legacy-local','11','SHOWCASE','listing-v6',@basis,'ON_SALE',1,3);
INSERT INTO bk_marketing.marketing_trade_draft_decision VALUES
    (@old_decision,@old_review,42,'reason-old-decide',@digest,'REQUEST_CHANGES',1,3),
    (@new_decision,@new_review,42,'reason-new-decide',@digest,'REQUEST_CHANGES',1,4);
-- 将合成中文按固定 UTF-8 字节送入独立探针，不依赖容器客户端的默认字符集。
SET @note_bytes='E4BB85E4BE9BE58685E983A8E7A4BAE4BE8B';
SET @note=CONVERT(UNHEX(@note_bytes) USING utf8mb4);
INSERT INTO bk_marketing.marketing_trade_draft_return_reason VALUES (@new_decision,@note);
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_decision d
LEFT JOIN bk_marketing.marketing_trade_draft_return_reason n ON n.decision_id=d.decision_id
WHERE d.decision_id=@old_decision AND n.reason IS NULL;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_decision d
JOIN bk_marketing.marketing_trade_draft_review r ON r.review_id=d.review_id AND r.actor_user_id=d.actor_user_id
JOIN bk_marketing.marketing_trade_draft_return_reason n ON n.decision_id=d.decision_id
WHERE d.actor_user_id=42 AND r.draft_id=@draft AND r.revision=2 AND HEX(n.reason)=@note_bytes;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_return_reason WHERE decision_id=@old_decision;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_return_reason WHERE decision_id=@new_decision;
SQL
)"
    if [ "$reason_probe" != "$(printf '1\n1\n0\n0')" ]; then
        printf 'Trade draft return reason probe expected counts 1,1,0,0; got %q\n' "$reason_probe" >&2
        exit 1
    fi
    printf '%s\n' 'Verified exact private return reason and compatible reasonless historical decision.'
fi
if [ -n "$baseline" ] && grep -Fxq 'marketing-trade-image-candidate-20261209-v1' <<<"$expected"; then
    image_candidate="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @draft='mtd-00000000-0000-4000-8000-000000000040';
SET @candidate='mti-00000000-0000-4000-8000-000000000040';
SET @batch='00000000-0000-4000-8000-000000000041';
SET @image='00000000-0000-4000-8000-000000000042';
SET @item='00000000-0000-4000-8000-000000000043';
SET @basis=CONCAT('signing-approval:',REPEAT('a',64));
SET @digest=UNHEX(REPEAT('b',64));
SET @image_hash=REPEAT('e',64);
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@draft,42,'legacy-local','11','SHOWCASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,1,42,'image-draft',UNHEX(REPEAT('c',64)),'legacy-local','11','SHOWCASE','listing-v5',
    @basis,'internal','synthetic',@digest,1);
INSERT INTO bk_marketing.marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (@batch,42,11);
INSERT INTO bk_marketing.marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
VALUES (@batch,@item,@image,1,@image_hash);
INSERT INTO bk_marketing.marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id)
VALUES (@image,1,@image_hash,42);
INSERT INTO bk_marketing.marketing_trade_image_candidate
VALUES (@candidate,@draft,1,42,'pick-image',UNHEX(REPEAT('d',64)),@digest,@image,1,@image_hash,'SHOWCASE','listing-v5',@basis,2);
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_candidate c
JOIN bk_marketing.marketing_trade_draft d ON d.draft_id=c.draft_id AND d.actor_user_id=c.actor_user_id
JOIN bk_marketing.marketing_draft_image_success s ON s.image_uuid=c.image_uuid AND s.image_revision=c.image_revision
JOIN bk_marketing.marketing_draft_image_batch b ON b.batch_id=s.batch_id
JOIN bk_marketing.marketing_draft_image_publication p ON p.image_uuid=s.image_uuid
WHERE c.candidate_id=@candidate AND c.actor_user_id=42 AND c.revision=1 AND c.image_uuid=@image AND c.image_hash=@image_hash
  AND d.source_system='legacy-local' AND b.owner_user_id=c.actor_user_id AND b.listing_id=CAST(d.source_id AS UNSIGNED)
  AND b.draft_content_id IS NULL AND p.owner_user_id=c.actor_user_id AND p.image_revision=c.image_revision AND p.image_hash=c.image_hash;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_review WHERE draft_id=@draft;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_candidate WHERE candidate_id=@candidate AND actor_user_id=43;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_candidate WHERE candidate_id=@candidate;
SQL
)"
    [ "$image_candidate" = "$(printf '1\n0\n0\n0')" ] || { echo 'Private image candidate was not limited to exact owned draft and edition' >&2; exit 1; }
    printf '%s\n' 'Verified trade image candidate binds the exact owned draft and generation without granting review or publication.'
fi
if [ -n "$baseline" ] && grep -Fxq 'marketing-trade-image-review-packet-20261209-v1' <<<"$expected"; then
    image_packet="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @draft='mtd-00000000-0000-4000-8000-000000000050';
SET @candidate='mti-00000000-0000-4000-8000-000000000050';
SET @packet='mtp-00000000-0000-4000-8000-000000000050';
SET @batch='00000000-0000-4000-8000-000000000051';
SET @image='00000000-0000-4000-8000-000000000052';
SET @item='00000000-0000-4000-8000-000000000053';
SET @basis=CONCAT('signing-approval:',REPEAT('a',64));
SET @digest=UNHEX(REPEAT('b',64));
SET @image_hash=REPEAT('e',64);
SET @bytes=UNHEX(REPEAT('1a',64));
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@draft,42,'legacy-local','11','SHOWCASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,1,42,'packet-draft',UNHEX(REPEAT('c',64)),'legacy-local','11','SHOWCASE','listing-v5',
    @basis,'internal','synthetic',@digest,1);
INSERT INTO bk_marketing.marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (@batch,42,11);
INSERT INTO bk_marketing.marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
VALUES (@batch,@item,@image,1,@image_hash);
INSERT INTO bk_marketing.marketing_trade_image_candidate
VALUES (@candidate,@draft,1,42,'pick-packet-image',UNHEX(REPEAT('d',64)),@digest,@image,1,@image_hash,'SHOWCASE','listing-v5',@basis,2);
INSERT INTO bk_marketing.marketing_trade_image_review_packet
VALUES (@packet,@candidate,@draft,1,42,'packet',UNHEX(REPEAT('f',64)),UNHEX(SHA2(@bytes,256)),@bytes,1,3);
UPDATE bk_marketing.marketing_trade_draft SET current_revision=2 WHERE draft_id=@draft;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_review_packet p
JOIN bk_marketing.marketing_trade_image_candidate c ON c.candidate_id=p.candidate_id AND c.draft_id=p.draft_id
AND c.revision=p.revision AND c.actor_user_id=p.actor_user_id
WHERE p.packet_id=@packet AND p.actor_user_id=42 AND p.revision=1 AND c.content_digest=@digest
  AND p.preview_hash=UNHEX(SHA2(p.preview_png,256)) AND p.preview_png=@bytes;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_review WHERE draft_id=@draft;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_review_packet WHERE packet_id=@packet AND actor_user_id=43;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_review_packet WHERE packet_id=@packet;
SQL
)"
    [ "$image_packet" = "$(printf '1\n0\n0\n0')" ] || { echo 'Private image review packet lost its original bytes or scope' >&2; exit 1; }
    printf '%s\n' 'Verified trade review packet freezes exact private PNG bytes and original draft revision without approval.'
fi
if [ -n "$baseline" ] && grep -Fxq 'marketing-trade-image-finding-20261209-v1' <<<"$expected"; then
    image_finding="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @draft='mtd-00000000-0000-4000-8000-000000000060';
SET @candidate='mti-00000000-0000-4000-8000-000000000060';
SET @packet='mtp-00000000-0000-4000-8000-000000000060';
SET @finding='mtf-00000000-0000-4000-8000-000000000060';
SET @batch='00000000-0000-4000-8000-000000000061';
SET @image='00000000-0000-4000-8000-000000000062';
SET @item='00000000-0000-4000-8000-000000000063';
SET @basis=CONCAT('signing-approval:',REPEAT('a',64));
SET @digest=UNHEX(REPEAT('b',64));
SET @image_hash=REPEAT('e',64);
SET @bytes=UNHEX(REPEAT('1a',64));
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@draft,42,'legacy-local','11','SHOWCASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,1,42,'finding-draft',UNHEX(REPEAT('c',64)),'legacy-local','11','SHOWCASE','listing-v5',
    @basis,'internal','synthetic',@digest,1);
INSERT INTO bk_marketing.marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (@batch,42,11);
INSERT INTO bk_marketing.marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
VALUES (@batch,@item,@image,1,@image_hash);
INSERT INTO bk_marketing.marketing_trade_image_candidate
VALUES (@candidate,@draft,1,42,'finding-image',UNHEX(REPEAT('d',64)),@digest,@image,1,@image_hash,'SHOWCASE','listing-v5',@basis,2);
INSERT INTO bk_marketing.marketing_trade_image_review_packet
VALUES (@packet,@candidate,@draft,1,42,'finding-packet',UNHEX(REPEAT('f',64)),UNHEX(SHA2(@bytes,256)),@bytes,1,3);
INSERT INTO bk_marketing.marketing_trade_image_finding
VALUES (@finding,@packet,42,'finding',UNHEX(REPEAT('a',64)),'USAGE_EVIDENCE_MISSING',4);
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_finding f
JOIN bk_marketing.marketing_trade_image_review_packet p ON f.packet_id=p.packet_id AND f.actor_user_id=p.actor_user_id
WHERE f.finding_id=@finding AND f.actor_user_id=42 AND f.reason_code='USAGE_EVIDENCE_MISSING'
AND p.preview_hash=UNHEX(SHA2(@bytes,256)) AND p.revision=1;
SELECT COUNT(*) FROM bk_marketing.marketing_publication_right WHERE content_id=@draft;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_decision d
JOIN bk_marketing.marketing_trade_draft_review r ON d.review_id=r.review_id WHERE r.draft_id=@draft;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_finding WHERE finding_id=@finding;
SQL
)"
    [ "$image_finding" = "$(printf '1\n0\n0\n0')" ] || { echo 'Image review finding did not remain an exact private rejection' >&2; exit 1; }
    printf '%s\n' 'Verified image changes request binds the private review packet without creating an approval or publication right.'
fi
if [ -n "$baseline" ] && grep -Fxq 'marketing-trade-draft-correction-20261209-v1' <<<"$expected"; then
    trade_correction="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @draft='mtd-00000000-0000-4000-8000-000000000060';
SET @candidate='mti-00000000-0000-4000-8000-000000000060';
SET @packet='mtp-00000000-0000-4000-8000-000000000060';
SET @finding='mtf-00000000-0000-4000-8000-000000000060';
SET @batch='00000000-0000-4000-8000-000000000061';
SET @image='00000000-0000-4000-8000-000000000062';
SET @item='00000000-0000-4000-8000-000000000063';
SET @basis=CONCAT('signing-approval:',REPEAT('a',64));
SET @digest=UNHEX(REPEAT('b',64));
SET @image_hash=REPEAT('e',64);
SET @bytes=UNHEX(REPEAT('1a',64));
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@draft,42,'legacy-local','11','SHOWCASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,1,42,'finding-draft',UNHEX(REPEAT('c',64)),'legacy-local','11','SHOWCASE','listing-v5',
    @basis,'internal','synthetic',@digest,1);
INSERT INTO bk_marketing.marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (@batch,42,11);
INSERT INTO bk_marketing.marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
VALUES (@batch,@item,@image,1,@image_hash);
INSERT INTO bk_marketing.marketing_trade_image_candidate
VALUES (@candidate,@draft,1,42,'finding-image',UNHEX(REPEAT('d',64)),@digest,@image,1,@image_hash,'SHOWCASE','listing-v5',@basis,2);
INSERT INTO bk_marketing.marketing_trade_image_review_packet
VALUES (@packet,@candidate,@draft,1,42,'finding-packet',UNHEX(REPEAT('f',64)),UNHEX(SHA2(@bytes,256)),@bytes,1,3);
INSERT INTO bk_marketing.marketing_trade_image_finding
VALUES (@finding,@packet,42,'finding',UNHEX(REPEAT('a',64)),'USAGE_EVIDENCE_MISSING',4);
UPDATE bk_marketing.marketing_trade_draft SET current_revision=2 WHERE draft_id=@draft AND actor_user_id=42 AND current_revision=1;
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,2,42,'new-edition',UNHEX(REPEAT('a',64)),'legacy-local','11','SHOWCASE','listing-v5',
    @basis,'internal','synthetic',@digest,5);
INSERT INTO bk_marketing.marketing_trade_draft_correction VALUES (@draft,2,42,@packet,@finding,1);
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_correction c
JOIN bk_marketing.marketing_trade_image_finding f ON f.finding_id=c.source_finding_id AND f.actor_user_id=c.actor_user_id
JOIN bk_marketing.marketing_trade_image_review_packet p ON p.packet_id=c.source_packet_id AND p.packet_id=f.packet_id
WHERE c.draft_id=@draft AND c.revision=2 AND c.source_revision=1 AND p.revision=1;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_candidate WHERE draft_id=@draft AND revision=2;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_review WHERE draft_id=@draft AND revision=2;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_correction WHERE draft_id=@draft;
SQL
)"
    [ "$trade_correction" = "$(printf '1\n0\n0\n0')" ] || { echo 'Draft remediation did not keep its original finding separate from the new revision' >&2; exit 1; }
    printf '%s\n' 'Verified trade draft correction links the exact finding without copying images or approvals.'
fi
if grep -Fxq 'marketing-trade-image-internal-confirmation-20261210-v1' <<<"$expected"; then
    image_internal="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @draft='mtd-00000000-0000-4000-8000-000000000064';
SET @candidate='mti-00000000-0000-4000-8000-000000000064';
SET @packet='mtp-00000000-0000-4000-8000-000000000064';
SET @confirmation='mtv-00000000-0000-4000-8000-000000000064';
SET @batch='00000000-0000-4000-8000-000000000065';
SET @image='00000000-0000-4000-8000-000000000066';
SET @item='00000000-0000-4000-8000-000000000067';
SET @basis=CONCAT('signing-approval:',REPEAT('a',64));
SET @digest=UNHEX(REPEAT('b',64));
SET @image_hash=REPEAT('e',64);
SET @bytes=UNHEX(REPEAT('1a',64));
INSERT INTO bk_marketing.marketing_trade_draft VALUES (@draft,42,'legacy-local','11','SHOWCASE',1);
INSERT INTO bk_marketing.marketing_trade_draft_revision
VALUES (@draft,1,42,'finding-draft',UNHEX(REPEAT('c',64)),'legacy-local','11','SHOWCASE','listing-v5',
    @basis,'internal','synthetic',@digest,1);
INSERT INTO bk_marketing.marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (@batch,42,11);
INSERT INTO bk_marketing.marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
VALUES (@batch,@item,@image,1,@image_hash);
INSERT INTO bk_marketing.marketing_trade_image_candidate
VALUES (@candidate,@draft,1,42,'finding-image',UNHEX(REPEAT('d',64)),@digest,@image,1,@image_hash,'SHOWCASE','listing-v5',@basis,2);
INSERT INTO bk_marketing.marketing_trade_image_review_packet
VALUES (@packet,@candidate,@draft,1,42,'finding-packet',UNHEX(REPEAT('f',64)),UNHEX(SHA2(@bytes,256)),@bytes,1,3);
INSERT INTO bk_marketing.marketing_trade_image_internal_confirmation
VALUES (@confirmation,@packet,42,'manual-review',UNHEX(REPEAT('a',64)),UNHEX(SHA2(@bytes,256)),4);
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_internal_confirmation c
JOIN bk_marketing.marketing_trade_image_review_packet p
  ON c.packet_id=p.packet_id AND c.actor_user_id=p.actor_user_id AND c.preview_hash=p.preview_hash
WHERE c.confirmation_id=@confirmation AND c.actor_user_id=42 AND p.draft_id=@draft AND p.revision=1;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_finding WHERE packet_id=@packet;
SELECT COUNT(*) FROM bk_marketing.marketing_publication_right WHERE content_id=@draft;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_draft_decision d
JOIN bk_marketing.marketing_trade_draft_review r ON d.review_id=r.review_id WHERE r.draft_id=@draft;
ROLLBACK;
SELECT COUNT(*) FROM bk_marketing.marketing_trade_image_internal_confirmation WHERE confirmation_id=@confirmation;
SQL
)"
    [ "$image_internal" = "$(printf '1\n0\n0\n0\n0')" ] || { echo 'Internal image confirmation did not stay private and exact' >&2; exit 1; }
    printf '%s\n' 'Verified internal image confirmation binds exact private PNG bytes without generating a publishing right or another approval.'
fi
if grep -Fxq 'customer-temporary-buyer-authorization-20261209-v1' <<<"$expected"; then
    temporary_buyers="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @contact = UNHEX(SHA2(UUID(),256));
SET @own_ref = UUID();
SET @other_ref = UUID();
SET @command = UUID();
INSERT INTO bk_customer.customer_temporary_buyer_person VALUES (@contact);
INSERT INTO bk_customer.customer_temporary_buyer_person VALUES (@contact)
ON DUPLICATE KEY UPDATE contact_lookup_key=contact_lookup_key;
INSERT INTO bk_customer.customer_temporary_buyer_owner VALUES (@own_ref,@contact,21,41,100);
INSERT INTO bk_customer.customer_temporary_buyer_owner VALUES (UUID(),@contact,21,41,200)
ON DUPLICATE KEY UPDATE buyer_ref=buyer_ref;
INSERT INTO bk_customer.customer_temporary_buyer_owner VALUES (@other_ref,@contact,22,42,300);
INSERT INTO bk_customer.customer_temporary_buyer_receipt VALUES (21,@command,@own_ref);
INSERT INTO bk_customer.customer_temporary_buyer_receipt VALUES (21,@command,@own_ref)
ON DUPLICATE KEY UPDATE buyer_ref=buyer_ref;
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_person WHERE contact_lookup_key=@contact;
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_owner WHERE contact_lookup_key=@contact;
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_owner WHERE buyer_ref=@own_ref AND owner_user_id=22;
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_receipt r
JOIN bk_customer.customer_temporary_buyer_owner o USING (buyer_ref,owner_user_id)
WHERE r.request_id=@command AND o.buyer_ref=@own_ref AND o.owner_user_id=21 AND o.verified_ms=100;
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code IN
    ('customer.temporary-buyer.read.own','customer.temporary-buyer.verify.own');
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_person WHERE contact_lookup_key=@contact;
SQL
)"
    [ "$temporary_buyers" = "$(printf '1\n2\n0\n1\n0\n0')" ] || { echo 'Temporary buyer ownership/receipt probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified one temporary contact, independent owner references and rollback without default permission grants.'
fi
if grep -Fxq 'customer-temporary-actual-viewing-20261209-v1' <<<"$expected"; then
    temporary_viewings="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @contact = UNHEX(SHA2(UUID(),256));
SET @buyer = UUID();
SET @trip = UUID();
SET @request_id = UUID();
SET @formal = (SELECT COUNT(*) FROM bk_customer.customer_actual_viewing_trip);
INSERT INTO bk_customer.customer_temporary_buyer_person VALUES (@contact);
INSERT INTO bk_customer.customer_temporary_buyer_owner VALUES (@buyer,@contact,21,41,100);
INSERT INTO bk_customer.customer_temporary_actual_viewing_trip VALUES
    (@trip,@buyer,21,41,@request_id,UNHEX(SHA2(@request_id,256)),300);
INSERT INTO bk_customer.customer_temporary_actual_viewing_trip VALUES
    (UUID(),@buyer,21,41,@request_id,UNHEX(SHA2(@request_id,256)),500)
ON DUPLICATE KEY UPDATE trip_id=trip_id;
INSERT INTO bk_customer.customer_temporary_actual_viewing_item
    (trip_id,ordinal_no,listing_id,verified_listing_version,occurred_ms,time_basis) VALUES
    (@trip,1,11,5,150,'BEFORE_SIGNING_APPROVAL'),(@trip,2,12,9,160,'ON_SALE_AT_CHECK');
SELECT COUNT(*) FROM bk_customer.customer_temporary_actual_viewing_trip
    WHERE temporary_buyer_ref=@buyer AND owner_user_id=21 AND trip_id=@trip AND recorded_ms=300;
SELECT COUNT(*) FROM bk_customer.customer_temporary_actual_viewing_item WHERE trip_id=@trip;
SELECT COUNT(*)=@formal FROM bk_customer.customer_actual_viewing_trip;
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_temporary_actual_viewing_trip WHERE temporary_buyer_ref=@buyer;
SQL
)"
    [ "$temporary_viewings" = "$(printf '1\n2\n1\n0')" ] || { echo 'Temporary actual viewing isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified temporary actual viewing receipt and both properties without changing formal history.'
fi
if grep -Fxq 'customer-temporary-buyer-link-auth-20261209-v1' <<<"$expected"; then
    buyer_links="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @contact = UNHEX(SHA2(UUID(),256));
SET @temp = UUID();
SET @trip = UUID();
SET @command = UUID();
SET @evidence = UUID();
INSERT INTO bk_customer.customer_profile(profile_type,name,mobile)
    VALUES ('CUSTOMER','Synthetic link fixture','000');
SET @formal_profile = LAST_INSERT_ID();
INSERT INTO bk_customer.customer_temporary_buyer_person VALUES (@contact);
INSERT INTO bk_customer.customer_temporary_buyer_owner VALUES (@temp,@contact,21,41,100);
INSERT INTO bk_customer.customer_temporary_actual_viewing_trip VALUES
    (@trip,@temp,21,41,'synthetic-link-trip',UNHEX(SHA2(@trip,256)),200);
INSERT INTO bk_customer.customer_temporary_buyer_link VALUES (@temp,21,41,@formal_profile,@evidence,0,300);
INSERT INTO bk_customer.customer_temporary_buyer_link VALUES (@temp,21,41,@formal_profile,@evidence,0,500)
ON DUPLICATE KEY UPDATE temporary_buyer_ref=temporary_buyer_ref;
INSERT INTO bk_customer.customer_temporary_buyer_link_receipt VALUES (21,@command,@temp);
INSERT INTO bk_customer.customer_temporary_buyer_link_receipt VALUES (21,@command,@temp)
ON DUPLICATE KEY UPDATE temporary_buyer_ref=temporary_buyer_ref;
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_link_receipt r
JOIN bk_customer.customer_temporary_buyer_link l USING (temporary_buyer_ref,owner_user_id)
JOIN bk_customer.customer_temporary_actual_viewing_trip t USING (temporary_buyer_ref,owner_user_id)
WHERE r.request_id=@command AND l.broker_id=41 AND l.formal_profile_id=@formal_profile
  AND l.linked_ms=300 AND t.trip_id=@trip AND t.recorded_ms=200;
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code='customer.temporary-buyer.link.own';
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_link WHERE temporary_buyer_ref=@temp;
SQL
)"
    [ "$buyer_links" = "$(printf '1\n0\n0')" ] || { echo 'Temporary buyer link isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified temporary buyer link keeps the original viewing and has no default grant.'
fi
if grep -Fxq 'customer-temporary-buyer-archive-auth-20261209-v1' <<<"$expected"; then
    restricted_archive="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @contact = UNHEX(SHA2(UUID(),256));
SET @temp = UUID();
SET @trip = UUID();
SET @cmd = UUID();
INSERT INTO bk_customer.customer_profile(profile_type,name,mobile,owner_user_id)
    VALUES ('CUSTOMER','Synthetic restricted archive','000',21);
SET @formal = LAST_INSERT_ID();
INSERT INTO bk_customer.customer_temporary_buyer_person VALUES (@contact);
INSERT INTO bk_customer.customer_temporary_buyer_owner VALUES (@temp,@contact,22,42,100);
INSERT INTO bk_customer.customer_temporary_actual_viewing_trip VALUES
    (@trip,@temp,22,42,'synthetic-archive-trip',UNHEX(SHA2(@trip,256)),200);
INSERT INTO bk_customer.customer_temporary_buyer_link VALUES (@temp,22,42,@formal,UUID(),0,300);
INSERT INTO bk_customer.customer_temporary_buyer_link_receipt VALUES (22,@cmd,@temp);
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_link l
JOIN bk_customer.customer_temporary_buyer_link_receipt r USING (temporary_buyer_ref,owner_user_id)
JOIN bk_customer.customer_temporary_actual_viewing_trip t USING (temporary_buyer_ref,owner_user_id)
JOIN bk_customer.customer_profile p ON p.id=l.formal_profile_id
WHERE p.owner_user_id=21 AND l.owner_user_id=22 AND l.broker_id=42 AND l.linked_ms=300
    AND r.request_id=@cmd AND t.trip_id=@trip AND t.recorded_ms=200;
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code='customer.temporary-buyer.archive.identity';
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_temporary_buyer_link WHERE temporary_buyer_ref=@temp;
SQL
)"
    [ "$restricted_archive" = "$(printf '1\n0\n0')" ] || { echo 'Restricted buyer archive isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified restricted buyer archive preserves owners and original trip.'
fi
if grep -Fxq 'customer-temporary-actual-viewing-feedback-auth-20261210-v1' <<<"$expected"; then
    temporary_feedback="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @contact = UNHEX(SHA2(UUID(),256));
SET @buyer = UUID();
SET @trip = UUID();
SET @rev = UUID();
SET @cmd = UUID();
INSERT INTO bk_customer.customer_temporary_buyer_person VALUES (@contact);
INSERT INTO bk_customer.customer_temporary_buyer_owner VALUES (@buyer,@contact,21,41,50);
INSERT INTO bk_customer.customer_temporary_actual_viewing_trip VALUES
    (@trip,@buyer,21,41,@trip,UNHEX(SHA2(@trip,256)),200);
INSERT INTO bk_customer.customer_temporary_actual_viewing_item
 (trip_id,ordinal_no,listing_id,verified_listing_version,occurred_ms,time_basis,intention,liked,concerns,next_step) VALUES
    (@trip,1,71,3,100,'BEFORE_SIGNING_APPROVAL','original',NULL,NULL,NULL);
INSERT INTO bk_customer.customer_temporary_actual_viewing_feedback
 (revision_id,trip_id,listing_id,feedback_version,confirmed_by_user_id,broker_id,confirmed_ms,request_id,
  intention,liked,concerns,next_step) VALUES
    (@rev,@trip,71,1,21,41,300,@cmd,NULL,'confirmed',NULL,NULL);
INSERT INTO bk_customer.customer_temporary_actual_viewing_feedback
 (revision_id,trip_id,listing_id,feedback_version,confirmed_by_user_id,broker_id,confirmed_ms,request_id,
  intention,liked,concerns,next_step) VALUES
    (UUID(),@trip,71,2,21,41,400,@cmd,NULL,'duplicate should not modify original',NULL,NULL)
ON DUPLICATE KEY UPDATE revision_id=revision_id;
SELECT COUNT(*) FROM bk_customer.customer_temporary_actual_viewing_feedback f
JOIN bk_customer.customer_temporary_actual_viewing_item i USING (trip_id,listing_id)
WHERE f.revision_id=@rev AND f.feedback_version=1 AND f.liked='confirmed' AND i.occurred_ms=100 AND i.intention='original';
SELECT COUNT(*) FROM bk_customer.customer_temporary_actual_viewing_feedback WHERE trip_id=@trip;
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code='customer.viewing.feedback.confirm.temporary.own';
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_temporary_actual_viewing_feedback WHERE trip_id=@trip;
SQL
)"
    [ "$temporary_feedback" = "$(printf '1\n1\n0\n0')" ] || { echo 'Temporary viewing feedback isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified temporary viewing feedback revisions preserve the original item and have no default grant.'
fi
if grep -Fxq 'customer-actual-viewing-feedback-auth-20261210-v1' <<<"$expected"; then
    viewing_feedback="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @trip = UUID();
SET @rev = UUID();
SET @cmd = UUID();
INSERT INTO bk_customer.customer_profile(profile_type,name,mobile,owner_user_id)
    VALUES ('CUSTOMER','Synthetic viewing feedback','000',21);
SET @buyer = LAST_INSERT_ID();
INSERT INTO bk_customer.customer_actual_viewing_trip VALUES
    (@trip,@buyer,21,41,@trip,UNHEX(SHA2(@trip,256)),200);
INSERT INTO bk_customer.customer_actual_viewing_item
 (trip_id,ordinal_no,listing_id,source_inquiry_id,checked_listing_version,occurred_ms,intention,liked,concerns,next_step)
 VALUES (@trip,1,71,111,'3',100,'original',NULL,NULL,NULL);
INSERT INTO bk_customer.customer_actual_viewing_feedback
 (revision_id,trip_id,listing_id,feedback_version,confirmed_by_user_id,broker_id,confirmed_ms,request_id,
  intention,liked,concerns,next_step) VALUES
    (@rev,@trip,71,1,21,41,300,@cmd,NULL,'confirmed',NULL,NULL);
INSERT INTO bk_customer.customer_actual_viewing_feedback
 (revision_id,trip_id,listing_id,feedback_version,confirmed_by_user_id,broker_id,confirmed_ms,request_id,
  intention,liked,concerns,next_step) VALUES
    (UUID(),@trip,71,2,21,41,400,@cmd,NULL,'duplicate should not modify original',NULL,NULL)
ON DUPLICATE KEY UPDATE revision_id=revision_id;
INSERT INTO bk_customer.customer_actual_viewing_feedback
 (revision_id,trip_id,listing_id,feedback_version,confirmed_by_user_id,broker_id,confirmed_ms,request_id,
  intention,liked,concerns,next_step) VALUES
    (UUID(),@trip,71,2,21,41,400,UUID(),NULL,NULL,NULL,NULL);
SELECT COUNT(*) FROM bk_customer.customer_actual_viewing_feedback WHERE trip_id=@trip;
SELECT COUNT(*) FROM bk_customer.customer_actual_viewing_feedback f
JOIN bk_customer.customer_actual_viewing_item i USING (trip_id,listing_id)
WHERE f.revision_id=@rev AND f.feedback_version=1 AND f.liked='confirmed' AND i.occurred_ms=100 AND i.intention='original';
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code='customer.viewing.feedback.confirm.own';
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_actual_viewing_feedback WHERE trip_id=@trip;
SQL
)"
    [ "$viewing_feedback" = "$(printf '2\n1\n0\n0')" ] || { echo 'Viewing feedback isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified viewing feedback revisions preserve the original item and have no default grant.'
fi
# 同一逐套只读最新有效时间；封存说明与不同来源不能替代时间修订。
if grep -Fxq 'customer-viewing-lifecycle-20261228-v1' <<<"$expected"; then
    viewing_lifecycle="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @trip = UUID();
INSERT INTO bk_customer.customer_viewing_lifecycle_event
 (event_id,source_kind,trip_id,listing_id,event_no,event_kind,previous_version,time_version,recorded_ms,event_ms,
  previous_occurred_ms,occurred_ms,time_basis,anomaly_reason,business_count_eligible,reason,actor_user_id,broker_id,
  request_id,request_hash,proof_listing_version,proof_request_id)
 VALUES
 (UUID(),'FORMAL',@trip,71,1,'TIME_CORRECTION',0,1,100,200,90,95,'SIGNING_APPROVAL_DAY',NULL,1,'合成更正',21,41,UUID(),UNHEX(SHA2(UUID(),256)),3,UUID()),
 (UUID(),'FORMAL',@trip,71,2,'TIME_CORRECTION',1,2,100,300,95,97,'AFTER_SIGNING_APPROVAL_DAY_ANOMALY','合成异常',0,'合成再次更正',21,41,UUID(),UNHEX(SHA2(UUID(),256)),4,UUID()),
 (UUID(),'FORMAL',@trip,71,3,'PROBLEM_NOTE',2,2,100,400,97,97,'AFTER_SIGNING_APPROVAL_DAY_ANOMALY','合成异常',0,'封存问题说明',21,41,UUID(),UNHEX(SHA2(UUID(),256)),NULL,NULL),
 (UUID(),'TEMPORARY',@trip,71,1,'TIME_CORRECTION',0,1,100,200,90,96,'ON_SALE_AT_CHECK',NULL,1,'临客单独更正',21,41,UUID(),UNHEX(SHA2(UUID(),256)),3,UUID());
SELECT COUNT(*) FROM bk_customer.customer_viewing_effective_time WHERE trip_id=@trip;
SELECT COUNT(*) FROM bk_customer.customer_viewing_effective_time WHERE source_kind='FORMAL' AND trip_id=@trip
 AND time_version=2 AND occurred_ms=97 AND business_count_eligible=0 AND anomaly_reason='合成异常';
SELECT COUNT(*) FROM bk_customer.customer_viewing_effective_time WHERE source_kind='TEMPORARY' AND trip_id=@trip
 AND time_version=1 AND occurred_ms=96 AND business_count_eligible=1;
SELECT COUNT(*) FROM bk_customer.customer_viewing_lifecycle_event WHERE trip_id=@trip;
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_viewing_lifecycle_event WHERE trip_id=@trip;
SQL
)"
    [ "$viewing_lifecycle" = "$(printf '2\n1\n1\n4\n0')" ] || { echo 'Viewing lifecycle effective time isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified viewing lifecycle latest correction per source and problem note isolation.'
fi
# 复挂牌间隙分类扩展须保留原真实时点、现行计数及旧异常约束。
if grep -Fxq 'customer-viewing-relisted-gap-20261228-v1' <<<"$expected"; then
    gap_probe="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @formal=UUID(); SET @temp=UUID(); SET @contact=UNHEX(SHA2(UUID(),256)); SET @ref=UUID();
INSERT INTO bk_customer.customer_profile(profile_type,name,mobile,owner_user_id)
 VALUES ('CUSTOMER','Synthetic relisted gap','000',21);
SET @buyer=LAST_INSERT_ID();
INSERT INTO bk_customer.customer_actual_viewing_trip
 (trip_id,buyer_id,owner_user_id,broker_id,request_id,request_hash,recorded_ms)
 VALUES (@formal,@buyer,21,41,@formal,UNHEX(SHA2(@formal,256)),200);
INSERT INTO bk_customer.customer_actual_viewing_item
 (trip_id,ordinal_no,listing_id,source_inquiry_id,checked_listing_version,occurred_ms,time_basis,anomaly_reason)
 VALUES (@formal,1,71,111,'7',100,'RELISTED_GAP_VIEWING',NULL),
        (@formal,2,72,112,'5',90,'AFTER_SIGNING_APPROVAL_DAY_ANOMALY','合成原异常');
INSERT INTO bk_customer.customer_temporary_buyer_person(contact_lookup_key) VALUES (@contact);
INSERT INTO bk_customer.customer_temporary_buyer_owner
 (buyer_ref,contact_lookup_key,owner_user_id,broker_id,verified_ms) VALUES (@ref,@contact,21,41,50);
INSERT INTO bk_customer.customer_temporary_actual_viewing_trip
 (trip_id,temporary_buyer_ref,owner_user_id,broker_id,request_id,request_hash,recorded_ms)
 VALUES (@temp,@ref,21,41,@temp,UNHEX(SHA2(@temp,256)),200);
INSERT INTO bk_customer.customer_temporary_actual_viewing_item
 (trip_id,ordinal_no,listing_id,verified_listing_version,occurred_ms,time_basis,business_count_eligible,anomaly_reason)
 VALUES (@temp,1,71,7,100,'RELISTED_GAP_VIEWING',1,NULL);
INSERT INTO bk_customer.customer_viewing_lifecycle_event
 (event_id,source_kind,trip_id,listing_id,event_no,event_kind,previous_version,time_version,recorded_ms,event_ms,
  previous_occurred_ms,occurred_ms,time_basis,anomaly_reason,business_count_eligible,reason,actor_user_id,broker_id,
  request_id,request_hash,proof_listing_version,proof_request_id)
 VALUES (UUID(),'FORMAL',@formal,71,1,'TIME_CORRECTION',0,1,200,300,100,101,'RELISTED_GAP_VIEWING',NULL,1,'合成更正',21,41,UUID(),UNHEX(SHA2(UUID(),256)),7,UUID());
SELECT COUNT(*) FROM bk_customer.customer_actual_viewing_item WHERE trip_id=@formal AND time_basis='RELISTED_GAP_VIEWING' AND occurred_ms=100 AND anomaly_reason IS NULL;
SELECT COUNT(*) FROM bk_customer.customer_actual_viewing_item WHERE trip_id=@formal AND time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY' AND occurred_ms=90;
SELECT COUNT(*) FROM bk_customer.customer_temporary_actual_viewing_item WHERE trip_id=@temp AND time_basis='RELISTED_GAP_VIEWING' AND occurred_ms=100 AND business_count_eligible=1;
SELECT COUNT(*) FROM bk_customer.customer_viewing_effective_time WHERE trip_id=@formal AND time_basis='RELISTED_GAP_VIEWING' AND occurred_ms=101 AND business_count_eligible=1;
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_viewing_lifecycle_event WHERE trip_id=@formal;
SQL
)"
    [ "$gap_probe" = "$(printf '1\n1\n1\n1\n0')" ] || { echo 'Relisted gap isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified counted relisted gap preserves original and effective times and old anomaly.'
fi
# 历史月审批同一事务中保留封存事实、原行程关联和报告版本；记录纯异常不会增加有效套数。
if grep -Fxq 'customer-viewing-history-20261228-v1' <<<"$expected"; then
    viewing_history="$(isolated_mysql <<'SQL'
START TRANSACTION;
SET @history_case = UUID();
SET @trip = UUID();
INSERT INTO bk_customer.customer_viewing_history_case
(case_id,company_id,broker_actor,broker_id,buyer_kind,buyer_ref,recorded_ms,revision_no,record_state,sealed_ms)
VALUES(@history_case,50,21,41,'FORMAL','9',300,2,'SEALED',400);
INSERT INTO bk_customer.customer_viewing_history_revision(case_id,revision_no,business_month,material,digest,recorded_ms)
VALUES(@history_case,1,'2025-11','{}',REPEAT('a',64),310),(@history_case,2,'2025-11','{}',REPEAT('b',64),320);
INSERT INTO bk_customer.customer_viewing_history_month_correction(original_kind,original_trip_id,case_id,original_recorded_ms,original_digest)
VALUES('FORMAL',@trip,@history_case,300,REPEAT('c',64));
INSERT INTO bk_customer.customer_viewing_history_decision(case_id,revision_no,reviewer_id,reviewer_store_org,decided_ms,verdict,reason,signed_evidence_digest)
VALUES(@history_case,1,30,882,330,'RETURN','核对',REPEAT('d',64)),(@history_case,2,30,882,400,'APPROVE',NULL,REPEAT('e',64));
INSERT INTO bk_customer.customer_viewing_history_sealed_item
(case_id,revision_no,ordinal_no,listing_id,company_id,occurred_store_org,business_month,occurred_ms,counted_day_class)
VALUES(@history_case,2,1,71,50,881,'2025-11',100,'SIGNING_APPROVAL_DAY'),(@history_case,2,2,72,50,881,'2025-11',110,'AFTER_SIGNING_APPROVAL_DAY_ANOMALY');
INSERT INTO bk_customer.customer_viewing_history_month_report_version
(company_id,actor_id,broker_id,business_month,report_version,source_case_id,approval_revision,report_stage,calculated_ms,eligible_trips,eligible_listings,anomaly_listings,unclassified_listings)
VALUES(50,21,41,'2025-11',1,@history_case,2,'BEFORE',400,0,0,0,0),(50,21,41,'2025-11',2,@history_case,2,'AFTER',400,1,1,1,0);
SELECT COUNT(*) FROM bk_customer.customer_viewing_history_revision WHERE case_id=@history_case;
SELECT COUNT(*) FROM bk_customer.customer_viewing_history_sealed_item WHERE case_id=@history_case AND occurred_store_org=881 AND counted_day_class='SIGNING_APPROVAL_DAY';
SELECT COUNT(*) FROM bk_customer.customer_viewing_history_sealed_item WHERE case_id=@history_case AND counted_day_class='AFTER_SIGNING_APPROVAL_DAY_ANOMALY';
SELECT COUNT(*) FROM bk_customer.customer_viewing_history_month_report_version WHERE source_case_id=@history_case AND ((report_version=1 AND eligible_listings=0) OR (report_version=2 AND eligible_listings=1 AND anomaly_listings=1));
SELECT COUNT(*) FROM bk_customer.customer_viewing_history_month_correction WHERE case_id=@history_case AND original_trip_id=@trip;
INSERT INTO bk_customer.customer_viewing_lifecycle_event
(event_id,source_kind,trip_id,listing_id,event_no,event_kind,previous_version,time_version,recorded_ms,event_ms,
 previous_occurred_ms,occurred_ms,time_basis,anomaly_reason,business_count_eligible,reason,actor_user_id,broker_id,
 request_id,request_hash,proof_listing_version,proof_request_id)
VALUES(UUID(),'HISTORY',@history_case,71,1,'PROBLEM_NOTE',2,2,300,500,100,100,'SIGNING_APPROVAL_DAY',NULL,1,
 '合成封存问题说明',21,41,UUID(),UNHEX(SHA2(UUID(),256)),NULL,NULL);
SELECT COUNT(*) FROM bk_customer.customer_viewing_lifecycle_event WHERE source_kind='HISTORY' AND trip_id=@history_case;
SELECT COUNT(*) FROM bk_customer.customer_viewing_effective_time WHERE source_kind='HISTORY' AND trip_id=@history_case;
ROLLBACK;
SELECT COUNT(*) FROM bk_customer.customer_viewing_history_case WHERE case_id=@history_case;
SQL
)"
    [ "$viewing_history" = "$(printf '2\n1\n1\n2\n1\n1\n0\n0')" ] || { echo 'Viewing history isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified historical viewing seal, anomaly exclusion, original link, report versions and rollback.'
fi
if grep -Fxq 'customer-viewing-history-auth-20261228-v1' <<<"$expected"; then
    viewing_history_role="$(isolated_mysql <<'SQL'
SELECT COUNT(*) FROM bk_auth.auth_role_permission rp JOIN bk_auth.auth_role r ON r.id=rp.role_id WHERE rp.permission_code='customer.viewing.history.review' AND r.role_code='MANAGER';
SELECT COUNT(*) FROM bk_auth.auth_role_permission rp JOIN bk_auth.auth_role r ON r.id=rp.role_id WHERE rp.permission_code='customer.viewing.history.review' AND r.role_code<>'MANAGER';
SQL
)"
    [ "$viewing_history_role" = "$(printf '1\n0')" ] || { echo 'Viewing history explicit manager role probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified historical viewing review only assigned to manager role in fresh migration.'
fi
# 首版私有原件按确切签约及版本关联；作废决定与状态效果分账，原成交保留。
if grep -Fxq 'listing-transfer-private-material-and-void-effect-20261228-v1' <<<"$expected"; then
    transfer_private="$(isolated_mysql <<'SQL'
START TRANSACTION;
INSERT INTO bk_listing.listing_info(title,address,layout,area,total_price,status,version,owner_customer_id,owner_user_id)
VALUES ('synthetic private transfer','synthetic address','2BR',70,100,'ON_SALE',1,901,123);
SET @private_listing=LAST_INSERT_ID(), @private_draft=UUID(), @private_sign=UUID(), @private_hold=UUID(), @private_approval=UUID();
SET @private_sub=UUID(), @private_attachment=UUID(), @private_completion=UUID(), @private_proposal=UUID(), @private_confirm=UUID();
INSERT INTO bk_listing.listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
VALUES(@private_draft,@private_listing,1,501,901,123,41,UUID(),1);
INSERT INTO bk_listing.listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,signed_at_ms,
 declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision,registered_company_id)
VALUES(@private_sign,@private_draft,@private_hold,123,UUID(),UNHEX(SHA2(UUID(),256)),1,100,'synthetic',UUID(),1,UUID(),1,2,'APPROVED',2,50);
INSERT INTO bk_listing.listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES(@private_listing,@private_hold,@private_sign,1);
INSERT INTO bk_listing.listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,request_hash,
 revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
VALUES(@private_approval,@private_listing,@private_sign,@private_hold,125,UUID(),UNHEX(SHA2(UUID(),256)),1,2,1,1,UNHEX(SHA2(UUID(),256)),'synthetic',3);
INSERT INTO bk_listing.listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,broker_id,request_id,request_hash,content_digest,reported_transfer_ms,evidence_note,revision_reason,submitted_ms)
VALUES(@private_sub,@private_listing,@private_sign,@private_approval,@private_hold,2,1,123,41,UUID(),UNHEX(SHA2(UUID(),256)),UNHEX(SHA2('synthetic',256)),4,'','',5);
INSERT INTO bk_listing.listing_transfer_attachment(attachment_id,listing_id,signing_id,actor_user_id,broker_id,file_name,content_type,total_bytes,sha256,chunk_count,created_ms,is_complete)
VALUES(@private_attachment,@private_listing,@private_sign,123,41,'synthetic.pdf','application/pdf',4,UNHEX(SHA2('test',256)),1,5,TRUE);
INSERT INTO bk_listing.listing_transfer_attachment_chunk(attachment_id,chunk_index,content) VALUES(@private_attachment,0,'test');
INSERT INTO bk_listing.listing_transfer_submission_attachment(submission_id,attachment_id) VALUES(@private_sub,@private_attachment);
INSERT INTO bk_listing.listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,signing_revision,submission_id,evidence_revision,content_digest,actor_user_id,request_id,request_hash,reason,transferred_ms,confirmed_ms)
VALUES(@private_completion,@private_listing,@private_sign,@private_approval,@private_hold,2,@private_sub,1,UNHEX(SHA2('synthetic',256)),126,UUID(),UNHEX(SHA2(UUID(),256)),'synthetic',4,6);
INSERT INTO bk_listing.listing_transfer_action_authority(action_id,action_kind,listing_id,signing_id,actor_user_id,company_id,broker_id,permission_revision,credential_epoch,permission_hash,signed_operation,recorded_ms)
VALUES(@private_sub,'SUBMIT',@private_listing,@private_sign,123,50,41,1,0,UNHEX(SHA2(UUID(),256)),'listing.transfer.evidence.write.own',5),
(@private_completion,'COMPLETE',@private_listing,@private_sign,126,50,NULL,1,0,UNHEX(SHA2(UUID(),256)),'listing.transfer.complete',6);
INSERT INTO bk_listing.listing_transfer_void_request(proposal_id,completion_id,company_id,proposer_user_id,proposer_key,completion_digest,proposal_digest,proposed_ms)
VALUES(@private_proposal,@private_completion,50,127,UUID(),UNHEX(SHA2(UUID(),256)),UNHEX(SHA2(UUID(),256)),7);
INSERT INTO bk_listing.listing_transfer_void_reason(proposal_id,reason,authority_version,permission_revision,credential_epoch)
VALUES(@private_proposal,'synthetic reason',1,1,1);
SELECT COUNT(*) FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@private_listing;
INSERT INTO bk_listing.listing_transfer_void_confirmation(confirmation_id,proposal_id,completion_id,proposer_user_id,reviewer_user_id,reviewer_key,decision_digest,confirmed_ms,authority_version,permission_revision,credential_epoch)
VALUES(@private_confirm,@private_proposal,@private_completion,127,128,UUID(),UNHEX(SHA2(UUID(),256)),8,1,1,1);
UPDATE bk_listing.listing_signing_registration SET status='CANCELLED',registration_revision=3 WHERE signing_id=@private_sign;
DELETE FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@private_listing AND hold_id=@private_hold;
UPDATE bk_listing.listing_info SET status='OFFLINE',version=2 WHERE id=@private_listing;
INSERT INTO bk_listing.listing_status_record(listing_id,from_status,to_status,action,reason,operator_user_id,request_id)
VALUES(@private_listing,'ON_SALE','OFFLINE','TRANSFER_VOID_OFFLINE','synthetic',128,@private_confirm);
SET @private_record=LAST_INSERT_ID();
INSERT INTO bk_listing.listing_transfer_void_effect(confirmation_id,completion_id,listing_id,signing_id,approval_id,released_hold_id,revision_before,revision_after,listing_version_before,listing_version_after,status_record_id,index_event_id,effected_ms)
VALUES(@private_confirm,@private_completion,@private_listing,@private_sign,@private_approval,@private_hold,2,3,1,2,@private_record,UUID(),8);
SELECT COUNT(*) FROM bk_listing.listing_transfer_submission_attachment m JOIN bk_listing.listing_transfer_attachment a ON a.attachment_id=m.attachment_id
 JOIN bk_listing.listing_transfer_attachment_chunk c ON c.attachment_id=a.attachment_id
 WHERE m.submission_id=@private_sub AND UNHEX(SHA2(c.content,256))=a.sha256;
SELECT COUNT(*) FROM bk_listing.listing_transfer_action_authority WHERE signing_id=@private_sign AND permission_revision=1;
SELECT COUNT(*) FROM bk_listing.listing_transfer_void_effect e JOIN bk_listing.listing_transfer_completion c ON c.completion_id=e.completion_id
 JOIN bk_listing.listing_info l ON l.id=e.listing_id WHERE e.confirmation_id=@private_confirm AND c.confirmed_ms=6 AND l.status='OFFLINE' AND l.version=2;
SELECT COUNT(*) FROM bk_listing.listing_signing_primary_hold WHERE listing_id=@private_listing;
ROLLBACK;
SELECT COUNT(*) FROM bk_listing.listing_transfer_attachment WHERE attachment_id=@private_attachment;
SELECT COUNT(*) FROM bk_listing.listing_transfer_void_effect WHERE confirmation_id=@private_confirm;
SQL
)"
    [ "$transfer_private" = "$(printf '1\n1\n2\n1\n0\n0\n0')" ] || { echo 'Private transfer material and void effect isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified private transfer attachment version, independent void effect, immutable completion and transaction rollback.'
fi
if grep -Fxq 'listing-temporary-appointment-auth-20261209-v1' <<<"$expected"; then
    temporary_appointments="$(isolated_mysql <<'SQL'
START TRANSACTION;
INSERT INTO bk_listing.listing_info(title,address,layout,area,total_price,status,version,owner_customer_id,owner_user_id)
    VALUES ('synthetic temp appointment','synthetic address','2BR',70,100,'ON_SALE',1,901,123);
SET @fixture_listing = LAST_INSERT_ID();
SET @buyer = UUID();
SET @appointment = UUID();
SET @command = UUID();
SET @digest = UNHEX(SHA2(@command,256));
INSERT INTO bk_listing.listing_temporary_viewing_appointment VALUES
    (@appointment,@fixture_listing,1,@buyer,123,41,@command,@digest,300,100,'SCHEDULED');
INSERT INTO bk_listing.listing_temporary_viewing_appointment VALUES
    (UUID(),@fixture_listing,1,@buyer,123,41,@command,@digest,300,200,'SCHEDULED')
ON DUPLICATE KEY UPDATE appointment_id=appointment_id;
SELECT COUNT(*) FROM bk_listing.listing_temporary_viewing_appointment WHERE listing_id=@fixture_listing
    AND appointment_id=@appointment AND temporary_buyer_ref=@buyer AND created_ms=100 AND status='SCHEDULED';
SELECT COUNT(*) FROM bk_listing.listing_viewing_appointment WHERE listing_id=@fixture_listing;
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code='customer.temporary-buyer.appointment.source.own';
ROLLBACK;
SELECT COUNT(*) FROM bk_listing.listing_temporary_viewing_appointment WHERE listing_id=@fixture_listing;
SQL
)"
    [ "$temporary_appointments" = "$(printf '1\n0\n0\n0')" ] || { echo 'Temporary appointment isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified temporary appointment receipt retained independently of formal viewing history.'
fi
if grep -Fxq 'listing-appointment-lifecycle-auth-20261209-v1' <<<"$expected"; then
    appointment_cancellations="$(isolated_mysql <<'SQL'
START TRANSACTION;
INSERT INTO bk_listing.listing_info(title,address,layout,area,total_price,status,version,owner_customer_id,owner_user_id)
    VALUES ('synthetic appointment lifecycle','synthetic address','2BR',70,100,'ON_SALE',1,901,123);
SET @fixture_listing = LAST_INSERT_ID();
SET @appointment = UUID();
SET @other = UUID();
SET @command = UUID();
SET @cancellation = UUID();
SET @digest = UNHEX(SHA2(@command,256));
INSERT INTO bk_listing.listing_viewing_appointment VALUES
    (@appointment,@fixture_listing,1,901,902,123,41,UUID(),@digest,300,100,'SCHEDULED');
INSERT INTO bk_listing.listing_temporary_viewing_appointment VALUES
    (@appointment,@fixture_listing,1,UUID(),123,41,UUID(),@digest,300,100,'SCHEDULED'),
    (@other,@fixture_listing,1,UUID(),123,41,UUID(),@digest,400,200,'SCHEDULED');
INSERT INTO bk_listing.listing_viewing_appointment_cancellation VALUES
    (@cancellation,'FORMAL',@appointment,@fixture_listing,123,41,@command,@digest,'synthetic reason',500)
ON DUPLICATE KEY UPDATE cancellation_id=cancellation_id;
UPDATE bk_listing.listing_viewing_appointment SET status='CANCELLED' WHERE appointment_id=@appointment;
INSERT INTO bk_listing.listing_viewing_appointment_cancellation VALUES
    (UUID(),'FORMAL',@appointment,@fixture_listing,123,41,@command,@digest,'synthetic reason',600),
    (UUID(),'TEMPORARY',@other,@fixture_listing,123,41,@command,@digest,'synthetic reason',601)
ON DUPLICATE KEY UPDATE cancellation_id=cancellation_id;
SELECT COUNT(*) FROM bk_listing.listing_viewing_appointment a
JOIN bk_listing.listing_viewing_appointment_cancellation c USING (appointment_id,listing_id,actor_user_id,broker_id)
WHERE a.appointment_id=@appointment AND a.status='CANCELLED' AND a.planned_ms=300 AND a.created_ms=100
    AND c.cancellation_id=@cancellation AND c.cancelled_ms=500 AND c.source_type='FORMAL';
SELECT COUNT(*) FROM bk_listing.listing_temporary_viewing_appointment WHERE listing_id=@fixture_listing AND status='SCHEDULED';
SELECT COUNT(*) FROM bk_listing.listing_viewing_appointment_cancellation WHERE listing_id=@fixture_listing;
SELECT COUNT(*) FROM bk_auth.auth_role_permission WHERE permission_code IN
    ('listing.viewing.appointment.read.own','listing.viewing.appointment.cancel.own');
ROLLBACK;
SELECT COUNT(*) FROM bk_listing.listing_viewing_appointment_cancellation WHERE cancellation_id=@cancellation;
SQL
)"
    [ "$appointment_cancellations" = "$(printf '1\n2\n1\n0\n0')" ] || { echo 'Appointment cancellation isolation probe failed' >&2; exit 1; }
    printf '%s\n' 'Verified appointment cancellation receipt and cross-source isolation.'
fi
if [ -n "$baseline" ] && [ "${BK_INITCHECK_STORE_PROBE:-}" = 1 ]; then
    container_id="$("${compose[@]}" ps --quiet mysql)"
    owner="$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}}:{{index .Config.Labels "com.docker.compose.service"}}' "$container_id")"
    [ "$owner" = "bk-initcheck-${nonce}:mysql" ] || { echo 'Refusing non-rehearsal MySQL container' >&2; exit 1; }
    # Linux CI can reach the isolated bridge from the Docker host; no host port is published.
    host="$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$container_id")"
    [[ "$host" =~ ^(10[.]|172[.](1[6-9]|2[0-9]|3[01])[.]|192[.]168[.])[0-9.]+$ ]] || exit 1
    probe_secret="$(openssl rand -hex 32)"
    isolated_mysql >/dev/null 2>&1 <<SQL
CREATE USER 'bk_initcheck_probe'@'%' IDENTIFIED BY '$probe_secret';
GRANT SELECT, UPDATE ON bk_marketing.marketing_workflow_draft TO 'bk_initcheck_probe'@'%';
GRANT SELECT, UPDATE ON bk_marketing.marketing_workflow_draft_revision TO 'bk_initcheck_probe'@'%';
SQL
    # UPDATE is needed by MySQL for SELECT ... FOR UPDATE; the probe calls only the repository read path.
    old_store="$legacy/MarketingDraftJdbcStore.java"
    git show "$baseline:marketing-content-service/src/main/java/com/bkanent/marketing/draft/MarketingDraftJdbcStore.java" >"$old_store"
    probe_tests=LegacyDraftStoreCompatibilityTest
    artifact_args=()
    build_env=(env -u MYSQL_ROOT_PASSWORD -u PLATFORM_OPERATIONS_DB_PASSWORD -u PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD)
    if [ "${BK_INITCHECK_PACKAGED_PROBE:-}" = 1 ]; then
        old_src="$legacy/artifact-source"
        mkdir -p "$old_src"
        git archive "$baseline" | tar -x -C "$old_src"
        (cd "$old_src"; "${build_env[@]}" mvn -B -s .mvn-settings.xml -pl marketing-content-service -am -Dmaven.test.skip=true package)
        "${build_env[@]}" mvn -B -s .mvn-settings.xml -pl marketing-content-service -am -Dmaven.test.skip=true package
        jar_name=marketing-content-service/target/marketing-content-service-1.0.0-SNAPSHOT.jar
        probe_tests+=,PackagedMarketingRollbackTest
        artifact_args=("-DrollbackLegacyMarketingJar=$old_src/$jar_name" "-DrollbackCurrentMarketingJar=$root/$jar_name")
    fi
    "${build_env[@]}" BK_ROLLBACK_MYSQL_HOST="$host" BK_ROLLBACK_MYSQL_SECRET="$probe_secret" \
        mvn -B -s .mvn-settings.xml -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
        "-Dtest=$probe_tests" "-DlegacyMarketingStoreSource=$old_store" "${artifact_args[@]}" test
    unset probe_secret
    if [ "${BK_INITCHECK_SITE_PROBE:-}" = 1 ]; then
        # Isolate all synthetic writes from the initialized and historical schema. Clone deployed column/index
        # definitions and collations (CREATE TABLE LIKE does not copy foreign keys).
        site_secret="$(openssl rand -hex 32)"
        site_tables=(marketing_campaign_account marketing_department_channel marketing_publication_right
            marketing_publication_delivery_attempt marketing_publication_delivery_use marketing_publication_delivery_correction
            marketing_publication_right_loss marketing_publication_site_version marketing_publication_site_head
            marketing_publication_site_image)
        {
            printf 'CREATE DATABASE bk_initcheck_site;\n'
            printf "CREATE USER 'bk_initcheck_site_probe'@'%%' IDENTIFIED BY '%s';\n" "$site_secret"
            for table in "${site_tables[@]}"; do
                printf 'CREATE TABLE bk_initcheck_site.%s LIKE bk_marketing.%s;\n' "$table" "$table"
                printf "GRANT SELECT, INSERT, UPDATE ON bk_initcheck_site.%s TO 'bk_initcheck_site_probe'@'%%';\n" "$table"
            done
        } | isolated_mysql >/dev/null 2>&1
        "${build_env[@]}" BK_SITE_PROBE_HOST="$host" BK_SITE_PROBE_SECRET="$site_secret" \
            mvn -B -s .mvn-settings.xml -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
            '-Dtest=PublicationOnSiteDisplayTest#displayReadAndDeadlineKeepExactChannelAndIndependentCoverage' \
            -DisolatedSiteMysql=true test
        unset site_secret
    fi
    if [ "$(read_history)" != "$before" ]; then
        echo 'Legacy store compatibility probe changed historical records' >&2
        exit 1
    fi
    printf 'Verified incumbent → legacy → incumbent draft-store read path without changing the upgraded MySQL volume.\n'
    if [ "${BK_INITCHECK_PACKAGED_PROBE:-}" = 1 ]; then
        printf 'Verified packaged Marketing boot, health and read scope across candidate → baseline → candidate.\n'
    fi
fi
printf 'Verified %s MySQL migrations and retained ledger after restart.\n' "$(wc -l <<<"$expected" | tr -d ' ')"
