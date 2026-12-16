verify_independent_text_department() {
    # 受管权限的既有合成角色不等于内部目标授权；初始目标与授权表均为空。
    sale_mysql_root bk_auth -e "INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
        SELECT 13,permission_code FROM auth_permission WHERE permission_code='marketing.draft.review.own'"
    sale_mysql_root bk_auth -e "UPDATE auth_user_authorization_state s JOIN auth_user_role u ON u.user_id=s.user_id
          SET s.permission_revision=s.permission_revision+1 WHERE u.role_id=13"
    local target=00000000-0000-4000-8000-000000000270 epoch
    epoch="$(sale_mysql_root bk_auth -e "SELECT s.credential_epoch FROM auth_user_authorization_state s
        JOIN auth_org_membership m ON m.user_id=s.user_id AND m.is_primary=1 AND m.status='ACTIVE'
        JOIN auth_org_unit d ON d.id=m.org_id AND d.org_type='DEPARTMENT' AND d.status='ACTIVE'
        WHERE s.user_id=103 AND d.id=81 AND d.parent_id=50 AND s.status='ACTIVE'")"
    [[ "$epoch" =~ ^[1-9][0-9]*$ ]]
    wait_frontend_mq_app_rpc marketing
    department_stage() {
        python3 "$p/packaged-independent-text-department-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    department_stage disabled
    stop_packaged_apps marketing
    sed -i '/^  independent-text-draft-v1:/,+1 s/enabled: false/enabled: true/;
            /^  independent-text-review-v1:/,+1 s/enabled: false/enabled: true/;
            /^  independent-text-department-application-v1:/,+1 s/enabled: false/enabled: true/' "$w/marketing.yml"
    if [[ "${BK_INDEPENDENT_TEXT_DEPARTMENT_ENQUEUE_PROBE:-0}" == 1 ]]; then
        sed -i '/^  independent-text-department-enqueue-v1:/,+1 s/enabled: false/enabled: true/' "$w/marketing.yml"
        queue_proof() {
            "${department_mq_java[@]}" "$p/DepartmentTextMqProbe.java" "$department_namesrv" "$department_topic"                 "$w/internal-department-synthetic.json" | tee -a "$logs/result.log"
        }
    fi
    launch_packaged_app marketing
    wait_frontend_mq_app_rpc marketing
    department_stage before-grant
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_independent_text_department_application')" == 0 ]]
    # 仅本轮合成数据库配置一份已知专项正本；业务无自授或公共配置入口。
    sale_mysql_root bk_marketing <<SQL
INSERT INTO marketing_independent_text_department_target VALUES ('$target',50,81,1,1);
INSERT INTO marketing_independent_text_department_grant VALUES ('$target',103,1,1,$epoch,1);
SQL
    department_stage authorized
    if [[ "${BK_INDEPENDENT_TEXT_DEPARTMENT_ENQUEUE_PROBE:-0}" == 1 ]]; then
        if ! department_stage queue-authorized; then
            "${department_mq_java[@]}" "$p/DepartmentTextMqProbe.java" "$department_namesrv" "$department_topic"                 --observe-offset | tee -a "$logs/result.log"
            return 1
        fi
        queue_proof
    fi
    department_snapshot() {
        sale_mysql_root bk_marketing <<'SQL'
START TRANSACTION READ ONLY;
SELECT CONCAT_WS(':', application_id,work_id,original_revision,original_sha256,review_id,decision_id,company_id,
                      department_id,actor_user_id,target_id,target_version,grant_version,credential_epoch,
                      command_id,command_sha256,scope_sha256,accepted_ms)
  FROM marketing_independent_text_department_application;
SELECT COUNT(*) FROM marketing_independent_text_department_application;
SELECT COUNT(*) FROM marketing_v2_publication_application;
SELECT COUNT(*) FROM marketing_publication_workflow;
SELECT COUNT(*) FROM marketing_publication_delivery_attempt;
COMMIT;
SQL
    }
    local original
    original="$(department_snapshot)"
    [[ "$original" == *$'\n1\n0\n0\n0' ]]
    stop_packaged_apps
    restart_sale_mysql
    for service in auth marketing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    department_stage cold
    if [[ "${BK_INDEPENDENT_TEXT_DEPARTMENT_ENQUEUE_PROBE:-0}" == 1 ]]; then
        department_stage queue-cold
        queue_proof
    fi
    [[ "$(department_snapshot)" == "$original" ]]
    sale_mysql_root bk_marketing -e "UPDATE marketing_independent_text_department_grant SET active=0,grant_version=2 WHERE target_id='$target'"
    department_stage revoked
    if [[ "${BK_INDEPENDENT_TEXT_DEPARTMENT_ENQUEUE_PROBE:-0}" == 1 ]]; then
        department_stage queue-revoked
        queue_proof
    fi
    [[ "$(department_snapshot)" == "$original" ]]
    [[ "$case_mq" == false && -z "$namesrv" && -z "$topic" ]]
    echo MARKETING_INDEPENDENT_TEXT_DEPARTMENT_APPLICATION_COLD_NO_DELIVERY_OK | tee -a "$logs/result.log"
}
