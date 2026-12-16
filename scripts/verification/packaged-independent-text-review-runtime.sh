verify_independent_text_review() {
    # 浏览器反例的专用合成角色没有独立原稿写点；另保留同公司有审核点的非本人反例。
    sale_mysql_root bk_auth -e "DELETE p FROM auth_role_permission p JOIN auth_user_role u ON u.role_id=p.role_id
        WHERE u.user_id=104 AND p.permission_code='marketing.draft.write.own'"
    stage() {
        python3 "$p/packaged-independent-text-review-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    review_roles() {
        if [[ "$1" == available ]]; then
            sale_mysql_root bk_auth -e "INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
                SELECT 13,permission_code FROM auth_permission WHERE permission_code='marketing.draft.review.own'"
        else
            sale_mysql_root bk_auth -e "DELETE FROM auth_role_permission WHERE role_id=13 AND permission_code='marketing.draft.review.own'"
        fi
        sale_mysql_root bk_auth -e "UPDATE auth_user_authorization_state s JOIN auth_user_role u ON u.user_id=s.user_id
             SET s.permission_revision=s.permission_revision+1 WHERE u.role_id=13"
    }
    wait_frontend_mq_app_rpc marketing
    stage disabled
    stop_packaged_apps marketing
    sed -i '/^  independent-text-draft-v1:/,+1 s/enabled: false/enabled: true/;
            /^  independent-text-review-v1:/,+1 s/enabled: false/enabled: true/' "$w/marketing.yml"
    launch_packaged_app marketing
    wait_frontend_mq_app_rpc marketing
    review_roles absent
    stage submit
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_review')" == 3 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_review_decision')" == 0 ]]
    review_roles available
    stage decide
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_review_decision')" == 2 ]]
    review_roles absent
    stage revoked
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_review_decision')" == 2 ]]
    review_roles available
    snapshot() {
        sale_mysql_root bk_marketing -e "SELECT CONCAT_WS(':',r.review_id,r.work_id,r.company_id,r.actor_user_id,
            r.original_revision,r.original_sha256,r.submit_scope_sha256,r.submitted_ms,d.decision_id,d.reviewer_user_id,
            d.decision_code,d.command_sha256,d.decided_scope_sha256,d.decided_ms)
            FROM marketing_independent_text_review r LEFT JOIN marketing_independent_text_review_decision d ON d.review_id=r.review_id
            ORDER BY r.review_id"
    }
    local original
    original="$(snapshot)"
    [[ "$(printf '%s\n' "$original" | wc -l)" == 3 ]]
    [[ "$original" == *:APPROVE:* && "$original" == *:RETURN_FOR_CHANGES:* ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_application')" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
    stop_packaged_apps
    restart_sale_mysql
    for service in auth marketing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    stage cold
    [[ "$(snapshot)" == "$original" ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_review_decision')" == 2 ]]
    echo MARKETING_INDEPENDENT_TEXT_2690_REVIEW_REAL_GATEWAY_COLD_NO_PUBLICATION_OK | tee -a "$logs/result.log"
    if [[ -n "${BK_INDEPENDENT_TEXT_REVIEW_BROWSER_HOOK:-}" ]]; then
        local before_drafts
        before_drafts="$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_draft')"
        if "$BK_INDEPENDENT_TEXT_REVIEW_BROWSER_HOOK" "$gwport" "$w/pass" >"$logs/independent-text-browser.log" 2>&1; then
            [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_draft')" == "$((before_drafts+1))" ]]
            echo MARKETING_INDEPENDENT_TEXT_BROWSER_REAL_GATEWAY_DRAFT_ONLY_OK | tee -a "$logs/result.log"
        else
            echo '独立原稿浏览器探针未通过；单独记录，不替换上面的后端冷验结果' | tee -a "$logs/result.log"
        fi
        [[ "$(snapshot)" == "$original" ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_application')" == 0 ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
    fi
}
