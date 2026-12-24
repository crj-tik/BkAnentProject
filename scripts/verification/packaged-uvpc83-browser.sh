# 仅以现行本人业务入口做隔离真实浏览器签发、流和凭据生命周期，不重跑旧版本迁移。
uvpc83_browser_run() {
    [[ "${mode:-}" == --interview-browser-auth && "${BK_UVPC83_INTERVIEW_BROWSER_NATIVE:-0}" == 1 ]]
    local current="$artifact_root/interview-service/target/interview-service-1.0.0-SNAPSHOT.jar"
    local node_bin
    node_bin="$(command -v node)"
    [[ "$(sale_mysql_root bk_interview < "$root/docker/mysql/checks/interview-turn-receipt-history.sql")" == 1 ]]
    python3 "$p/packaged-studio52-native.py" model "$w" "$agentport" "$gwport" > "$logs/uvpc83-model.log" 2>&1 &
    children[interviewmodel]=$!
    wait_http interviewmodel "$agentport" /fixture-ready
    interview52_app interviewA "$platformport" "$platformrpc" browser "$current"
    python3 "$p/packaged-studio52-native.py" browser-seed "$w" "$gwport" "$viteport" | tee "$logs/uvpc83-seed.log"
    (cd "$front"; exec env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 VITE_DEV_PROXY_TARGET="http://127.0.0.1:$gwport" \
      "$node_bin" ./node_modules/vite/bin/vite.js --host 127.0.0.1 --port "$viteport" --strictPort) > "$logs/uvpc83-vite.log" 2>&1 &
    children[vite]=$!
    wait_http vite "$viteport" /interviews
    env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 BK_UVPC83_INTERVIEW_BROWSER_NATIVE=1 \
      BK_UVPC83_RUNTIME_DIR="$w" STUDIO_TEST_ORIGIN="http://127.0.0.1:$viteport" \
      PLAYWRIGHT_MODULE="$PLAYWRIGHT_MODULE" CHROMIUM_BIN="$CHROMIUM_BIN" \
      "$node_bin" "$p/packaged-uvpc83-browser.mjs" | tee "$logs/uvpc83-browser.log"
    # 真实一次受理、原回执及话轮物理记录与模型调用数共同对账，读取/撤票/重领不制造新话轮。
    [[ "$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',COUNT(*),SUM(receipt_status='COMPLETED'),SUM(receipt_origin='NATIVE'))
        FROM interview_turn_receipt")" == 1:1:1 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',COUNT(*),SUM(role='RESPONDENT'),SUM(role='INTERVIEWER'))
        FROM interview_turn")" == 2:1:1 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE ticket_hash NOT REGEXP '^[a-f0-9]{64}$'")" == 0 ]]
    [[ "$(wc -l < "$w/interview52-model-count")" == 1 ]]
    local first second extra expired unrelated sid other_sid creator_rev admin_rev foreign_rev
    read -r first second extra expired unrelated sid other_sid creator_rev admin_rev foreign_rev < <(python3 -c 'import json,sys;a=json.load(open(sys.argv[1])); ids=a["ids"]; assert len(ids)==5 and len(set(ids))==5; print(*ids,a["sid"],a["otherSid"],a["creatorRevision"],a["adminRevision"],a["foreignRevision"])' "$w/uvpc-ticket-authorized-revocations.json")
    for value in "$first" "$second" "$extra" "$expired" "$unrelated" "$sid" "$other_sid" "$creator_rev" "$admin_rev" "$foreign_rev"; do
        [[ "$value" =~ ^[1-9][0-9]{0,17}$ ]]
    done
    [[ "$sid" != "$other_sid" ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE revoked_at IS NOT NULL")" == 3 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE id=$first AND session_id=$sid AND user_id=87007302
       AND revision=2 AND revoked_at IS NOT NULL AND revoked_by_user_id=87007301 AND revoked_operation='interview.initiate'
       AND revoked_by_permission_revision=$creator_rev")" == 1 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE id=$second AND session_id=$sid AND user_id=87007302
       AND revision=2 AND revoked_at IS NOT NULL AND revoked_by_user_id=87007304 AND revoked_operation='interview.credential.revoke.all'
       AND revoked_by_permission_revision=$admin_rev")" == 1 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE id=$extra AND session_id=$sid AND user_id=87007302
       AND revision=2 AND revoked_at IS NOT NULL AND revoked_by_user_id=87007303 AND revoked_operation='interview.credential.revoke.all'
       AND revoked_by_permission_revision=$foreign_rev")" == 1 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE revoked_at IS NULL
       AND (revision<>1 OR revoked_by_user_id IS NOT NULL OR revoked_by_permission_revision IS NOT NULL OR revoked_operation IS NOT NULL)")" == 0 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE (id=$expired AND session_id=$sid OR id=$unrelated AND session_id=$other_sid)
       AND revoked_at IS NULL AND revision=1")" == 2 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='interview.credential.revoke.all'")" == 0 ]]
    echo INTERVIEW_ADMIN_TICKET_NATIVE_ACTUAL_CREATOR_EXPLICIT_OPERATORS_ACTOR_REVISION_EXACT_THREE_ONLY_UNRELATED_UNCHANGED_OK
    echo UVPC83_NATIVE_REAL_BROWSER_ORIGINAL_ONE_RECEIPT_ONE_MODEL_ZERO_REPLAY_OK
}
