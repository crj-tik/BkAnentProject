verify_independent_text_draft() {
    # 本回环反例只有真实登录，无个人稿写点；不改权威角色目录或生产配置。
    sale_mysql_root bk_auth -e "DELETE p FROM auth_role_permission p JOIN auth_user_role u ON u.role_id=p.role_id
        WHERE u.user_id=104 AND p.permission_code='marketing.draft.write.own'"
    stage() {
        python3 "$p/packaged-independent-text-draft-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    marketing_http_ready() {
        local status
        for _ in $(seq 1 180); do
            status="$(curl --noproxy '*' --max-time 2 -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$marketingport/actuator/health" || true)"
            [[ "$status" != 000 && -n "$status" ]] && return 0
            sleep .2
        done
        return 1
    }
    wait_frontend_mq_app_rpc marketing
    marketing_http_ready
    stage disabled
    stop_packaged_apps marketing
    # 只为本次合成回环服务开候选，不改正式配置或发布通道。
    sed -i '/^  independent-text-draft-v1:/,+1 s/enabled: false/enabled: true/' "$w/marketing.yml"
    launch_packaged_app marketing
    wait_frontend_mq_app_rpc marketing
    marketing_http_ready
    stage warm
    local result
    accepted() {
        sale_mysql_root bk_marketing -e 'SELECT CONCAT_WS(":",work_id,company_id,actor_user_id,command_id,revision_no,
            content_sha256,origin_evidence,ingress_binding_sha256,signed_scope_sha256,recorded_ms)
            FROM marketing_independent_text_draft'
    }
    result="$(accepted)"
    [[ "$result" =~ ^[a-f0-9-]+:50:103:[a-f0-9-]+:1:[a-f0-9]{64}:DECLARED_ORIGINAL_TEXT:[a-f0-9]{64}:[a-f0-9]{64}:[0-9]+$ ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_draft')" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_application')" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
    stop_packaged_apps
    restart_sale_mysql
    for service in auth marketing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    marketing_http_ready
    stage cold
    [[ "$(accepted)" == "$result" ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_draft')" == 1 ]]
    echo MARKETING_INDEPENDENT_TEXT_2680_REAL_GATEWAY_NATIVE_COLD_NO_PUBLISH_OK | tee -a "$logs/result.log"
}
