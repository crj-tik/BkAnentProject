# 只在当前明确授权的独占隔离分支运行，不接触其它应用、数据或目标。
interview52_prepare() {
    [[ "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    [[ "$(sale_mysql_root bk_interview -e 'SELECT COUNT(*) FROM interview_session')" == 0 ]]
    [[ "$(sale_mysql_root bk_interview -e 'SELECT COUNT(*) FROM interview_turn_receipt')" == 0 ]]
    grep -Fx 'Verified interview-turn-receipt-20261223-v1' "$logs/mysql-migrations.log" >/dev/null
    # 只给本次独占数据库内的合成发起人已有协助点，站外或其它角色不变。
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role(id,role_code,role_name) VALUES (87007322,'PILOT_INTERVIEW52_ASSIST','隔离访谈协助');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 87007322,permission_code FROM auth_permission WHERE permission_code='interview.assist' AND active=1;
INSERT INTO auth_user_role(user_id,role_id) VALUES (87007301,87007322);
SQL
    [[ "$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(permission_code) FROM auth_role_permission WHERE role_id=87007322")" == interview.assist ]]
    local pw
    pw="$(openssl rand -hex 32)"
    sale_mysql_root <<SQL
CREATE USER 'bk_interview52'@'127.0.0.1' IDENTIFIED BY '$pw';
GRANT SELECT, INSERT, UPDATE, DELETE ON bk_interview.* TO 'bk_interview52'@'127.0.0.1';
SQL
    interview52_audience=', interview-service'
    interview52_gateway_audience='      interview-service: interview-service'
    interview52_gateway_route="            - id: interview-service
              uri: http://127.0.0.1:$platformport
              predicates: [Path=/interviews/**]"
    cat > "$w/interview52.yml" <<YML
spring:
  datasource:
    username: bk_interview52
    password: $pw
    driver-class-name: com.mysql.cj.jdbc.Driver
    url: "jdbc:mysql://127.0.0.1:$mysql_port/bk_interview?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
  ai:
    alibaba:
      a2a:
        server:
          enabled: false
interview:
  authorization:
    enabled: true
    authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
service:
  identity:
    key-id: interview-rehearsal
    private-key-file: $w/agent.pem
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  memory:
    key-id: interview-rehearsal
    private-key-file: $w/agent.pem
YML
}

interview52_app() {
    local name="$1" http="$2" rpc="$3" phase="$4" jarfile="$5" flag
    local -a flags=()
    for flag in "${base[@]}"; do
        if [[ "$flag" == --spring.ai.deepseek.base-url=* ]]; then
            flags+=("--spring.ai.deepseek.base-url=http://127.0.0.1:$agentport")
        else flags+=("$flag"); fi
    done
    # 只在本次浏览器独占验收用已支持的最短真实 TTL，实际等待自然到期；产品默认不变。
    if [[ "${mode:-}" == --interview-browser-auth ]]; then
        [[ "${BK_UVPC83_INTERVIEW_BROWSER_NATIVE:-0}" == 1 ]]
        flags+=(--interview.authorization.participant-ticket-ttl-minutes=1)
    fi
    "${java_local[@]}" "${auth_rpc_args[@]}" "$unused_memory_ref" -jar "$jarfile" "${flags[@]}" "$no_nacos_a2a" \
      --spring.application.name=interview-service "--server.port=$http" "--dubbo.protocol.port=$rpc" \
      "--spring.config.location=file:$w/interview52.yml" > "$logs/$name-$phase.log" 2>&1 &
    children["$name"]=$!
    wait_http "$name" "$http" /actuator/health/liveness
}

interview52_run() {
    local current="$artifact_root/interview-service/target/interview-service-1.0.0-SNAPSHOT.jar"
    local backup_before backup_after migrated_before
    python3 "$p/packaged-studio52-native.py" model "$w" "$agentport" "$gwport" > "$logs/interview52-model.log" 2>&1 &
    children[interviewmodel]=$!
    wait_http interviewmodel "$agentport" /fixture-ready
    local probe=(python3 "$p/packaged-studio52-native.py")
    interview52_app interviewA "$platformport" "$platformrpc" old "$old_interview"
    "${probe[@]}" old "$w" "$gwport" "$viteport" | tee "$logs/interview52-old.log"
    stop_one interviewA
    backup_before="$(sale_mysql_root bk_interview -e "SELECT SHA2(CONCAT_WS(':',id,session_id,idempotency_key,role,probe_move,sanitized_content,created_at),256) FROM interview_turn ORDER BY id")"
    [[ -n "$backup_before" && "$(sale_mysql_root bk_interview -e 'SELECT COUNT(*) FROM interview_turn_receipt')" == 0 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',COUNT(*),SUM(role='RESPONDENT'),SUM(role='INTERVIEWER'))
         FROM interview_turn WHERE idempotency_key IN ('studio52-old-wait:in','studio52-old-wait')")" == 1:1:0 ]]
    sale_mysql_root bk_interview < "$root/sql/migrations/20261223_interview_turn_receipt.sql"
    [[ "$(sale_mysql_root bk_interview < "$root/docker/mysql/checks/interview-turn-receipt.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM bk_schema_migration
          WHERE migration_id='interview-turn-receipt-history-20261224-v1'")" == 0 ]]
    echo STUDIO52_NATIVE_MANAGED_3040_REPEAT_NO_LEGACY_BACKFILL_OK
    # 原制品停写后真正走完整迁移清单；不得回填未知身份或原参数。
    local -a managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
        BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
        MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
    "${managed[@]}" > "$logs/interview52-3050-upgrade.log" 2>&1
    grep -Fx 'Verified previously applied interview-turn-receipt-20261223-v1' "$logs/interview52-3050-upgrade.log" >/dev/null
    grep -Fx 'Verified interview-turn-receipt-history-20261224-v1' "$logs/interview52-3050-upgrade.log" >/dev/null
    [[ "$(sale_mysql_root bk_interview < "$root/docker/mysql/checks/interview-turn-receipt-history.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',COUNT(*),SUM(receipt_status='COMPLETED'),
             SUM(receipt_status='OUTCOME_UNKNOWN'),SUM(actor_id IS NULL AND input_hash IS NULL AND accepted_at_ms IS NULL AND reply IS NULL))
          FROM interview_turn_receipt WHERE receipt_origin='MIGRATED_HISTORY'")" == 2:1:1:2 ]]
    migrated_before="$(interview52_snapshot | sha256sum)"
    "${managed[@]}" > "$logs/interview52-3050-repeat.log" 2>&1
    grep -Fx 'Verified previously applied interview-turn-receipt-history-20261224-v1' "$logs/interview52-3050-repeat.log" >/dev/null
    # 明确重复受管SQL本身也是幂等，不只依赖迁移登记短路。
    sale_mysql_root bk_interview < "$root/sql/migrations/20261224_interview_turn_receipt_history.sql"
    [[ "$(sale_mysql_root bk_interview < "$root/docker/mysql/checks/interview-turn-receipt-history.sql")" == 1 ]]
    [[ "$(interview52_snapshot | sha256sum)" == "$migrated_before" ]]
    backup_after="$(sale_mysql_root bk_interview -e "SELECT SHA2(CONCAT_WS(':',id,session_id,idempotency_key,role,probe_move,sanitized_content,created_at),256) FROM interview_turn ORDER BY id")"
    [[ "$backup_before" == "$backup_after" ]]
    echo STUDIO52_NATIVE_MANAGED_3050_MIGRATES_ONLY_PROVEN_HISTORY_AND_REPEATS_WITHOUT_WRITING_ORIGINALS_OK
    interview52_app interviewA "$platformport" "$platformrpc" warm "$current"
    interview52_app interviewB "$listingport" "$listingrpc" warm "$current"
    sed "s@http://127.0.0.1:$platformport@http://127.0.0.1:$listingport@g" "$w/gateway.yml" > "$w/gateway-b.yml"
    boot gatewayB gateway "$viteport" "$agentrpc" interview "${auth_rpc_args[@]}" "--spring.config.location=file:$w/gateway-b.yml"
    wait_http gatewayB "$viteport" /auth/health
    "${probe[@]}" warm "$w" "$gwport" "$viteport" | tee "$logs/interview52-warm.log"
    interview52_snapshot > "$w/interview52-before.tsv"
    stop_one interviewA
    stop_one interviewB
    restart_sale_mysql
    interview52_app interviewA "$platformport" "$platformrpc" cold "$current"
    interview52_app interviewB "$listingport" "$listingrpc" cold "$current"
    "${probe[@]}" cold "$w" "$gwport" "$viteport" | tee "$logs/interview52-cold.log"
    diff -q "$w/interview52-before.tsv" <(interview52_snapshot)
    [[ "$(sale_mysql_root bk_interview -e "
      SELECT CONCAT_WS(':',COUNT(*),SUM(receipt_status='COMPLETED'),SUM(receipt_status='WAIT'),SUM(receipt_status='FAILED'))
       FROM interview_turn_receipt WHERE receipt_origin='NATIVE'")" == '5:3:1:1' ]]
    [[ "$(sale_mysql_root bk_interview -e "
      SELECT CONCAT_WS(':',COUNT(*),SUM(receipt_status='COMPLETED'),SUM(receipt_status='OUTCOME_UNKNOWN'),
        SUM(actor_id IS NULL AND input_hash IS NULL AND accepted_at_ms IS NULL AND reply IS NULL))
       FROM interview_turn_receipt WHERE receipt_origin='MIGRATED_HISTORY'")" == '2:1:1:2' ]]
    [[ "$(sale_mysql_root bk_interview < "$root/docker/mysql/checks/interview-turn-receipt-history.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_interview -e "
      SELECT CONCAT_WS(':',SUM(role='RESPONDENT'),SUM(role='INTERVIEWER'),SUM(role='DIRECTOR'))
       FROM interview_turn")" == '6:4:1' ]]
    [[ "$(sale_mysql_root bk_interview -e "
      SELECT COUNT(*) FROM interview_participant_ticket WHERE ticket_hash NOT REGEXP '^[a-f0-9]{64}$'")" == 0 ]]
    [[ "$(wc -l < "$w/interview52-model-count")" == 1 ]]
    echo STUDIO52_NATIVE_COLD_ORIGINAL_AND_LEGACY_RECEIPTS_ONE_MODEL_ZERO_REPLAY_OK
}

interview52_snapshot() {
    sale_mysql_root bk_interview -e "
      SELECT session_id,request_key,actor_id,input_hash,receipt_status,SHA2(reply,256),closed,error_code,accepted_at_ms,
        receipt_origin,source_input_turn_id,source_reply_turn_id,source_reply_hash
        FROM interview_turn_receipt ORDER BY session_id,request_key;
      SELECT id,session_id,idempotency_key,role,probe_move,turn_seq,SHA2(sanitized_content,256)
        FROM interview_turn ORDER BY id;"
}
