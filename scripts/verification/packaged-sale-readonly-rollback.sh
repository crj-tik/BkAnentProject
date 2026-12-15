#!/usr/bin/env bash
# 仅切换两份制品；旧进程没有业务库写权限，也没有投递或调度入口。
verify_sale_rollback_artifacts() {
    local base
    base="$(realpath "${BK_SALE_ROLLBACK_BASELINE:?请提供 decd957 基线制品目录}")"
    readonly old_agent="$base/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar"
    readonly old_marketing="$base/marketing-content-service/target/marketing-content-service-1.0.0-SNAPSHOT.jar"
    local agent_sha="${BK_SALE_ROLLBACK_AGENT_SHA256:-f7e9a8e00e9be55aa1ff89c53b8c8e1cac006aa19755d89fb6b13115a5e2eafb}"
    local marketing_sha="${BK_SALE_ROLLBACK_MARKETING_SHA256:-b2b0b3c618437813fb3a47d6ce9152aa6d63ce8e9613d9cf270928c496f64eeb}"
    [[ "$agent_sha" =~ ^[0-9a-f]{64}$ && "$marketing_sha" =~ ^[0-9a-f]{64}$ ]]
    printf '%s  %s\n' "$agent_sha" "$old_agent" "$marketing_sha" "$old_marketing" | sha256sum --check --status
    # 不允许拿两份候选包冒充基线，即使提供了对应散列。
    ! cmp -s "$old_agent" "$root/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar"
    ! cmp -s "$old_marketing" "$root/marketing-content-service/target/marketing-content-service-1.0.0-SNAPSHOT.jar"
    printf 'PACKAGED_ROLLBACK_BASELINE_ARTIFACTS_OK decd95759fc440807716d710626f7c105e17155a\n'
    readonly compat_agent="${BK_SALE_COMPAT_AGENT_JAR:-}"
    if [[ -n "$compat_agent" ]]; then
        local compat_sha="${BK_SALE_COMPAT_AGENT_SHA256:?回退兼容包须提供独立封签}"
        [[ "$compat_sha" =~ ^[0-9a-f]{64}$ && -f "$compat_agent" ]]
        printf '%s  %s\n' "$compat_sha" "$compat_agent" | sha256sum --check --status
        ! cmp -s "$compat_agent" "$old_agent"
        ! cmp -s "$compat_agent" "$root/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar"
        printf 'PACKAGED_ROLLBACK_SEPARATE_COMPAT_ARTIFACT_OK\n'
    fi

}

launch_readonly_sale_app() {
    local name="$1" archive="$2" stage="$3" file="$w/$1-rollback-db.yaml"; shift 3
    local -n original_args="packaged_${name}_argv"
    local -a old_args=()
    local value
    for value in "${original_args[@]}"; do
        case "$value" in
            "$root/$name"-service/target/*|"$root/marketing-content-service"/target/marketing-content-service-*.jar)
                value="$archive" ;;
            "--spring.config.additional-location=file:$w/$name-db.yaml")
                value="--spring.config.additional-location=file:$file" ;;
        esac
        old_args+=("$value")
    done
    [[ " ${old_args[*]} " == *" $archive "* && " ${old_args[*]} " == *" --spring.config.additional-location=file:$file "* ]]
    [[ -s "$file" ]]
    "${old_args[@]}" "$@" > "$logs/$name-$stage.log" 2>&1 &
    app_pids["$name"]=$!
}

sale_readonly_sql_proof() {
    "${java_env[@]}" BK_SALE_MYSQL_READ_PW="$marketing_read_pw" BK_SALE_AGENT_MYSQL_READ_PW="$agent_read_pw" \
        "$java_bin" -cp "$cp" "$p/PackagedSaleRollbackGrants.java" "$agentdb" "$marketingdb"
}

expect_historical_agent_to_refuse_readonly_boot() {
    local pid="${app_pids[agent]}" attempt
    for attempt in $(seq 1 45); do
        kill -0 "$pid" 2>/dev/null || break
        sleep 1
    done
    ! kill -0 "$pid" 2>/dev/null
    local status=0
    wait "$pid" || status=$?
    [[ "$status" -eq 1 ]]
    grep -Fq "Error creating bean with name 'supervisorAsyncTaskService': Invocation of init method failed" "$logs/agent-rollback.log"
    grep -Fq "UPDATE command denied to user 'bk_sale_agent_reader'@'127.0.0.1' for table 'agent_async_task'" "$logs/agent-rollback.log"
    unset 'app_pids[agent]'
    printf 'PACKAGED_ROLLBACK_HISTORICAL_AGENT_READONLY_BOOT_BLOCKED\n'
}

sale_fallback_agent_ledger() {
    "${java_env[@]}" BK_SALE_MYSQL_READ_PW="$marketing_read_pw" BK_SALE_AGENT_MYSQL_READ_PW="$agent_read_pw" \
        BK_SALE_MEMORY_MYSQL_READ_PW="$memory_read_pw" "$java_bin" -cp "$cp" "$p/PackagedSavedSaleLedger.java" \
        "$w/save-result.json" "$marketingdb" "$agentdb" "$memorydb"
}

sale_rollback_read() {
    python3 "$p/packaged-listing-source-rehearsal.py" "$gwport" "$listingport" "$customerrpc" "$w/pass" "$marketingport" \
        "${case_args[@]}" "$@"
}

sale_receipt_read() {
    local phase="$1"; shift
    "${java_env[@]}" BK_SALE_MYSQL_READ_PW="$marketing_read_pw" "$java_bin" -cp "$cp" \
        "$p/PackagedConvertedCaseRightsLedger.java" "$marketingdb" "$w/case-result.json" "$@" | tee "$logs/db-$phase.log"
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" "$w/case-result.json" \
        > "$logs/mq-$phase.log" 2>&1
    grep -Fx 'PACKAGED_CASE_MQ_RECEIPT_READBACK_OK' "$logs/mq-$phase.log"
}

launch_readonly_rollback_marketing() {
    launch_readonly_sale_app marketing "$1" "$2" \
        --marketing.campaign.dispatch-enabled=false --marketing.campaign.publication-mq.enabled=false \
        --marketing.campaign.publication-mq.namesrv-address=127.0.0.1:1 \
        --marketing.campaign.xiaohongshu.login.enabled=false --marketing.campaign.xiaohongshu.delivery.enabled=false \
        --marketing.publication-loss.worker-enabled=false --marketing.publication-loss.notices-enabled=false \
        --marketing.publication-image-update.notices-enabled=false \
        --marketing.publication-image-update.share-withdrawal-notices-enabled=false \
        --marketing.derivative-withdrawal.notice-preparation-enabled=false \
        --marketing.derivative-withdrawal.notice-dispatch-enabled=false
}

run_sale_readonly_rollback() {
    local -a retained=()
    local n
    for n in auth gateway listing customer memory; do retained+=("${app_pids[$n]}"); done
    sale_readonly_sql_proof
    if [[ "$case_group_queue_loss" == 1 ]]; then
        sale_rollback_read --read-current
    fi
    sale_receipt_read before-rollback
    if [[ -n "$compat_agent" ]]; then
        [[ -s "$w/compat-pending-original.json" ]]
    fi
    printf 'spring:\n  datasource:\n    username: bk_sale_agent_reader\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' \
        "$agent_read_pw" > "$w/agent-rollback-db.yaml"
    printf 'spring:\n  datasource:\n    username: bk_sale_reader\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' \
        "$marketing_read_pw" > "$w/marketing-rollback-db.yaml"

    # 先停止新版两进程，旧进程连接各自单库只读账号；其他五个进程保持原 PID。
    stop_packaged_apps agent marketing
    launch_readonly_rollback_marketing "$old_marketing" rollback
    launch_readonly_sale_app agent "$old_agent" rollback --agent.distributed.async-runtime.enabled=false
    # KI-376：历史 Agent 的启动复位会写库，即使停调度也不能运行；禁止给旧进程补写权限。
    expect_historical_agent_to_refuse_readonly_boot
    sale_rollback_read --read-baseline
    sale_fallback_agent_ledger
    sale_receipt_read during-rollback

    if [[ -n "$compat_agent" ]]; then
        # 原包的启动拒绝必须先真实出现；随后只切换新衍生包，不给历史 Agent 增加任何权限。
        launch_readonly_sale_app agent "$compat_agent" compat-readonly --agent.distributed.async-runtime.enabled=false
        sale_readonly_sql_proof
        sale_rollback_read --read-compatible
        sale_fallback_agent_ledger
        sale_receipt_read compat-readonly
        diff -u <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-before-rollback.log") \
            <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-compat-readonly.log")
        stop_packaged_apps agent
    fi

    # 保持旧 Marketing 和同一数据库；只让修正后的新 Agent 用原只读账号启动。
    launch_readonly_sale_app agent "$root/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar" readonly-candidate \
        --agent.distributed.async-runtime.enabled=false
    sale_rollback_read --read-candidate-readonly
    sale_fallback_agent_ledger
    sale_receipt_read candidate-readonly

    stop_packaged_apps agent marketing
    app_stage=-restored
    if [[ "$case_group_queue_loss" == 1 ]]; then
        # 恢复候选时仍用数据库只读权限，保留外发、入队和任务调度的硬关闭。
        launch_readonly_rollback_marketing "$root/marketing-content-service/target/marketing-content-service-1.0.0-SNAPSHOT.jar" restored
        launch_readonly_sale_app agent "$root/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar" restored \
            --agent.distributed.async-runtime.enabled=false
        sale_readonly_sql_proof
    elif [[ "$restore_write_probe" == 1 ]]; then
        # 只恢复候选的业务库写入。生产者连配置也关闭，不让候选误补投。
        launch_packaged_app marketing --marketing.campaign.publication-mq.enabled=false \
            --marketing.campaign.publication-mq.namesrv-address=127.0.0.1:1
        launch_packaged_app agent --agent.distributed.async-runtime.enabled=false
    else
        launch_packaged_app marketing
        launch_packaged_app agent
    fi
    sale_rollback_read --read-restored
    sale_receipt_read after-rollback
    local phase
    for phase in during-rollback candidate-readonly after-rollback; do
        diff -u <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-before-rollback.log") \
            <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-$phase.log")
    done
    if [[ "$restore_write_probe" == 1 ]]; then
        sale_rollback_read "$w/restore-write.json" --write-restored
        sale_receipt_read after-restore-write "$w/restore-write.json"
        diff -u <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-before-rollback.log") \
            <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-after-restore-write.log")
        printf 'PACKAGED_ROLLBACK_WRITABLE_DRAFT_NO_REPLAY_OK\n'
    fi
    if [[ "$restore_mq_probe" == 1 ]]; then
        # 回切本地生产者后，先证明原主题未补投，再接受新稿的单独明确确认。
        sale_rollback_read "$w/restored-mq.json" --enqueue-restored
        "${java_env[@]}" BK_SALE_MYSQL_READ_PW="$marketing_read_pw" "$java_bin" -cp "$cp" \
            "$p/PackagedConvertedCaseRightsLedger.java" "$marketingdb" "$w/restored-mq.json"
        "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" "$w/restored-mq.json" \
            > "$logs/mq-after-restore-send.log" 2>&1
        grep -Fx 'PACKAGED_ROLLBACK_MQ_TWO_EXACT_MESSAGES_OK' "$logs/mq-after-restore-send.log"
        diff -u <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-before-rollback.log" | sed 's/ max=1 / max=2 /') \
            <(grep '^MQ_COLD_SNAPSHOT .* offset=0 ' "$logs/mq-after-restore-send.log")
    fi
    if [[ "$case_group_queue_loss" == 1 ]]; then
        for phase in before-rollback during-rollback candidate-readonly after-rollback; do
            [[ "$(grep -c '^MQ_COLD_SNAPSHOT ' "$logs/mq-$phase.log")" == 3 ]]
            [[ "$(grep -c '^PACKAGED_CASE_GROUP_QUEUE_DB_SNAPSHOT ' "$logs/db-$phase.log")" == 1 ]]
            diff -u <(grep '^PACKAGED_CASE_GROUP_QUEUE_DB_SNAPSHOT ' "$logs/db-before-rollback.log") \
                <(grep '^PACKAGED_CASE_GROUP_QUEUE_DB_SNAPSHOT ' "$logs/db-$phase.log")
        done
        printf 'PACKAGED_ROLLBACK_GROUP_HISTORY_AND_BROKER_UNCHANGED_OK\n'
    fi
    local index=0
    for n in auth gateway listing customer memory; do
        [[ "${app_pids[$n]}" == "${retained[$index]}" ]]
        kill -0 "${retained[$index]}"
        index=$((index + 1))
    done
    printf 'PACKAGED_SALE_MARKETING_READONLY_ROLLBACK_AND_AGENT_RESTORED_OK\n'
}
