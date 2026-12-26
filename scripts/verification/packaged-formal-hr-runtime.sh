#!/usr/bin/env bash
# 只由原本的 source-only 单栈脚本调用；不单独启动端口或修改外部库。
hr_full_scope_args(){
    local q=handoff.hr-rehearsal pfx=handoff.hr-rehearsal.case-authority tag pin
    local shared=(--spring.profiles.active=local,handoff-hr-rehearsal --server.max-http-request-header-size=32KB "--$q.enabled=true" "--$q.company-id=50")
    for tag in auth marketing source-customer source-listing source-marketing source-agent; do
        case "$tag" in auth) pin=auth;; marketing) pin=hr-case-marketing;; *) pin="$tag";; esac
        shared+=("--$pfx.$tag.key-id=$pin-rehearsal" "--$pfx.$tag.public-key=$(cat "$w/$pin.pub")")
    done
    local origin=("--$q.customer-origin.marketing-key-id=hr-case-marketing-rehearsal" "--$q.customer-origin.marketing-public-key=$(cat "$w/hr-case-marketing.pub")"
        "--$q.customer-origin.customer-key-id=source-customer-rehearsal" "--$q.customer-origin.customer-public-key=$(cat "$w/source-customer.pub")")
    hr_auth_props=("${shared[@]}" --auth.authorization.work-store-history-enabled=true "--$q.case-authority-enabled=true")
    hr_customer_props=("${shared[@]}" "${origin[@]}" "--$q.customer-origin-enabled=true" "--$q.customer-domain-enabled=true"
        "--$q.customer-creation-coverage-enabled=true" "--$q.customer-lifecycle-enabled=true" "--$q.case-visibility-enabled=true"
        "--$q.customer-origin.customer-private-key-file=$w/source-customer.pem" "--$pfx.source-customer.private-key-file=$w/source-customer.pem")
    hr_listing_props=("${shared[@]}" "--$q.listing-case-execution-enabled=true" "--$q.listing-physical-vacancy-enabled=true"
        "--$q.listing-scope-admission-enabled=true" "--$q.case-visibility-enabled=true" "--$pfx.source-listing.private-key-file=$w/source-listing.pem")
    hr_agent_props=("${shared[@]:1}" --spring.profiles.active=handoff-hr-rehearsal "--$q.agent-case-execution-enabled=true" "--$q.agent-physical-vacancy-enabled=true"
        "--$q.agent-scoped-admission-enabled=true" "--$q.agent-original-business-enabled=true" "--$q.agent-original-click-enabled=true"
        "--$q.case-visibility-enabled=true" "--$pfx.source-agent.private-key-file=$w/source-agent.pem")
    hr_marketing_props=("${shared[@]:1}" --spring.profiles.active=handoff-hr-rehearsal "${origin[@]}" "--$q.customer-origin-enabled=true" "--$q.customer-domain-enabled=true"
        "--$q.customer-origin.marketing-private-key-file=$w/hr-case-marketing.pem"
        "--$q.case-visibility-enabled=true" "--$q.case-authority-enabled=true" "--$q.case-workflow-enabled=true"
        "--$q.activate-four-domain-registry=true" "--$q.case-human-commands-enabled=true" "--$q.case-maintenance-enabled=true"
        "--$q.marketing-private-use-enabled=true" "--$q.marketing-private-only-domain-enabled=true" "--$q.media-origin-enabled=true" "--$q.private-import-origin-enabled=true"
        "--$q.listing-case-execution-enabled=true" "--$q.listing-physical-vacancy-enabled=true" "--$q.listing-scope-admission-enabled=true"
        "--$q.agent-case-execution-enabled=true" "--$q.agent-physical-vacancy-enabled=true" "--$q.agent-scoped-admission-enabled=true"
        "--$pfx.marketing.private-key-file=$w/hr-case-marketing.pem" "--$pfx.source-marketing.private-key-file=$w/source-marketing.pem")
    if [[ "${hr_repeat_probe:-0}" == 1 || ( "$hr_role111_capacity" == 1 && "${BK_CUSTOMER_ROLE111_NATIVE:-0}" == 1 ) ]]; then
        hr_marketing_props+=("--$q.case-source-diagnostic=true")
    fi
    if [[ "$hr_role111_capacity" == 1 ]]; then hr_listing_props+=("--$q.listing-customer-transport-probe=true"); fi
    if [[ "$hr_v2_publication_probe" == 1 ]]; then
        # 新验收只启真实站内申请和原队列；不启站内展示、不启旧渠道。
        hr_marketing_props+=(--marketing.publication.application-v2.enabled=true
             --marketing.publication.application-contract-2.enabled=true
             --marketing.publication.application-v2-queue.enabled=true "--$q.workflow-review-origin-enabled=true"
             "--$q.linked-store-review-case-enabled=true" "--$q.marketing-publication-v2-follow-up-enabled=true")
        hr_agent_props+=(--marketing.publication.application-v2.enabled=true --marketing.publication.application-contract-2.enabled=true
             "--$q.linked-store-review-case-enabled=true" "--$q.marketing-publication-v2-follow-up-enabled=true")
    fi
    if [[ "${sales22_waitlist_probe:-0}" == 1 ]]; then
        hr_auth_props+=(--auth.authorization.signing-waitlist-current-check-enabled=true --handoff.hr-rehearsal.listing-scope-admission-enabled=true)
        hr_customer_props+=(--customer.signing-waitlist-current-check-enabled=true
            --customer.signing-waitlist-current.listing-key-id=listing-signing-rehearsal
            "--customer.signing-waitlist-current.listing-public-key=$(cat "$w/listing.pub")"
            --customer.signing-waitlist-current.key-id=source-customer-rehearsal
            "--customer.signing-waitlist-current.public-key=$(cat "$w/source-customer.pub")"
            "--customer.signing-waitlist-current.private-key-file=$w/source-customer.pem")
        hr_listing_props+=(--listing.signing-waitlist.enabled=true --listing.signing-waitlist.station-notice-enabled=true
            --listing.signing-waitlist.expire-interval-ms=300 --listing.signing-waitlist.notice-interval-ms=500
            "--listing.signing-waitlist.isolated-clock-file=$w/sales22-business-ms"
            --listing.signing-waitlist.current-proof.key-id=listing-signing-rehearsal
            "--listing.signing-waitlist.current-proof.private-key-file=$w/listing.pem"
            --listing.signing-waitlist.current-proof.customer-key-id=source-customer-rehearsal
            "--listing.signing-waitlist.current-proof.customer-public-key=$(cat "$w/source-customer.pub")"
            --listing.signing-collaboration.enabled=true --listing.transfer-review.termination-enabled=true)
    fi
    if [[ "$hr_nonempty_probe" == 1 || "$hr_combined_probe" == 1 ]]; then hr_listing_props+=("--$q.listing-formal-appointment-case-enabled=true"); fi
    if [[ "$hr_combined_probe" == 1 ]]; then hr_listing_props+=("--$q.listing-linked-returned-transfer-enabled=true"); fi
    if [[ "${hr_multimember_probe:-0}" == 1 ]]; then hr_listing_props+=("--$q.listing-linked-pending-signing-enabled=true"); fi
    if [[ "${hr_store_continuation_probe:-0}" == 1 ]]; then
        hr_listing_props+=("--$q.store-continuation-enabled=true")
        hr_marketing_props+=("--$q.store-continuation-enabled=true")
        hr_agent_props+=("--$q.store-continuation-enabled=true")
    fi
    if [[ "${hr_completed_trade_probe:-0}" == 1 ]]; then
        hr_listing_props+=("--$q.listing-completed-trade-enabled=true")
        hr_marketing_props+=("--$q.marketing-completed-trade-case-enabled=true" "--$q.trade-draft-origin-enabled=true")
    fi
    if [[ "${hr_internal_case_mq_probe:-0}" == 1 ]]; then
        hr_marketing_props+=(--marketing.hr-internal-case-mq.enabled=true)
    fi
    if [[ "${hr_trade_void_probe:-0}" == 1 ]]; then
        hr_listing_props+=(--listing.transfer-review.void-enabled=true)
        hr_marketing_props+=(--marketing.publication.application-v2-site.enabled=true
            --marketing.publication.application-v2.enabled=true
            --marketing.publication.completed-case-site.enabled=true
            --marketing.publication.completed-case-site.notice-interval-ms=1000
            --marketing.publication.completed-case-site.notice-key-id=marketing-trade-void-rehearsal
            "--marketing.publication.completed-case-site.notice-private-key-file=$w/marketing-trade-void.pem")
    fi
    if [[ "${hr_store_original_review_probe:-0}" == 1 ]]; then
        hr_marketing_props+=("--$q.workflow-review-origin-enabled=true" "--$q.linked-store-review-case-enabled=true")
        hr_agent_props+=("--$q.linked-store-review-case-enabled=true")
    fi
    if [[ "$hr_linked_probe" == 1 ]]; then
        hr_listing_props+=("--$q.linked-store-save-enabled=true")
        hr_marketing_props+=("--$q.linked-store-save-enabled=true" "--$q.workflow-save-origin-enabled=true")
        hr_agent_props+=("--$q.linked-store-save-enabled=true")
    fi
    if [[ "$hr_station_rights_probe" == 1 ]]; then
        hr_listing_props+=("--$q.listing-linked-pending-signing-enabled=true")
        hr_marketing_props+=("--$q.marketing-direct-source-enabled=true" "--$q.marketing-linked-direct-case-enabled=true")
    fi
    if [[ "${hr_studio_domain_probe:-0}" == 1 ]]; then
        hr_marketing_props+=(--marketing.derivative.studio-watch.enabled=true)
    fi
    if [[ "${hr_shared_root_probe:-0}" == 1 || ( "$hr_role111_capacity" == 1 && "${BK_CUSTOMER_ROLE111_NATIVE:-0}" == 1 ) ]]; then
        hr_marketing_props+=("--$q.marketing-direct-source-enabled=true" "--$q.marketing-linked-direct-case-enabled=true"
            "--marketing.publication.work-grant.enabled=true" "--marketing.image-evidence.key-id=hr-shared-root-media"
            "--marketing.image-evidence.public-key=$(cat "$w/hr-shared-root-media.pub")")
    fi
    if [[ "${hr_site_display_probe:-0}" == 1 ]]; then
        hr_marketing_props+=(--marketing.publication.application-v2.enabled=true --marketing.publication.application-v2-site.enabled=true
            "--$q.marketing-site-loss-enabled=true")
        hr_agent_props+=(--marketing.publication.application-v2.enabled=true "--$q.site-application-evidence-enabled=true")
    fi
    if [[ "${hr_dual_pending_probe:-0}" == 1 ]]; then
        hr_auth_props+=("--$q.listing-scope-admission-enabled=true")
        hr_listing_props+=("--$q.listing-collaboration-origin-enabled=true" "--$q.listing-linked-original-dual-pending-seller-enabled=true")
    fi
    hr_full_rpc HrHandoffEffectiveVisibilityRpc "$marketingrpc" handoff-hr-case-effective-visibility-isolated-v1 1.0
    hr_customer_rpc=("$hr_rpc_arg"); hr_listing_rpc=("$hr_rpc_arg"); hr_agent_rpc=("$hr_rpc_arg")
    hr_full_rpc HrHandoffAuthorityRpc "$authrpc" handoff-hr-case-authority-isolated-v1 1.0
    hr_marketing_rpc=("$hr_rpc_arg")
    hr_full_rpc HrHandoffCustomerOriginRpc "$customerrpc" handoff-hr-customer-origin-isolated-v1 1.0
    hr_marketing_rpc+=("$hr_rpc_arg")
    hr_full_rpc HrHandoffCustomerDomainRpc "$customerrpc" handoff-hr-customer-domain-isolated-v1 1.0
    hr_marketing_rpc+=("$hr_rpc_arg")
    hr_full_rpc HrHandoffListingVacantRpc "$listingrpc" isolated-hr-case-listing 1.0.0
    hr_marketing_rpc+=("$hr_rpc_arg")
    hr_full_rpc HrHandoffAgentExecutionRpc "$agentrpc" isolated-hr-case-agent 1.0.0
    hr_marketing_rpc+=("$hr_rpc_arg")
    if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" == 1 ]]; then
        # 本次正式业务正常回环；不对普通旧入口打开任何后台协议。
        [[ "$hr_role111_capacity" == 1 && "$hr_role111_coexist" == 1 && "${BK_CUSTOMER_ROLE111_NATIVE:-0}" == 1
            && "${hr_repeat_probe:-0}" == 1 && "${customer_role110_hr_probe:-0}" == 1 && "${sales22_waitlist_probe:-0}" == 1 ]] || return 64
        local protocol=( "--$q.review-command-enabled=true" "--$q.command-state-enabled=true" "--$q.inventory-evidence-rpc-enabled=true" )
        local local_pages=( "--$q.domain-snapshot-task-enabled=true" "--$q.domain-prepare-page-enabled=true" "--$q.domain-final-page-enabled=true" "--$q.committed-page-enabled=true" )
        local authorities=( "--$q.batch-prepare-enabled=true" "--$q.final-prepare-page-enabled=true" "--$q.final-activate-enabled=true" "--$q.background-review-enabled=true" )
        local central_url="dubbo://[::1]:$marketingrpc/com.bkanent.common.authz.HrHandoffCommandStateRpc?group=handoff-hr-command-state-isolated-v1&version=1.0&serialization=fastjson2ctor"
        local central_prop="--$q.paged-rpc.central=$central_url"
        hr_auth_props+=("${protocol[@]}" "${authorities[@]}" "$central_prop" "--$q.inventory-evidence-worker-enabled=true")
        hr_customer_props+=("${protocol[@]}" "${local_pages[@]}" "$central_prop")
        hr_listing_props+=("${protocol[@]}" "${local_pages[@]}" "$central_prop")
        hr_agent_props+=("${protocol[@]}" "${local_pages[@]}" "$central_prop")
        hr_marketing_props+=("${protocol[@]}" "${local_pages[@]}" "${authorities[@]}" "$central_prop" "--$q.paged-case-execution-enabled=true")
        local kind iface port domain route group
        for kind in inventory background-review review-command batch-authority final-authority activate-authority; do
            case "$kind" in
                inventory) iface=HrHandoffInventoryEvidenceRpc; group=handoff-hr-inventory-evidence-isolated-v1;;
                background-review) iface=HrHandoffBackgroundReviewRpc; group=handoff-hr-background-review-isolated-v1;;
                review-command) iface=HrHandoffReviewCommandRpc; group=handoff-hr-review-command-isolated-v1;;
                batch-authority) iface=HrHandoffBatchPrepareRpc; group=handoff-hr-batch-prepare-isolated-v1;;
                final-authority) iface=HrHandoffFinalPreparePageRpc; group=handoff-hr-final-prepare-page-isolated-v1;;
                activate-authority) iface=HrHandoffFinalActivateRpc; group=handoff-hr-final-activate-isolated-v1;;
            esac
            route="--$q.paged-rpc.$kind=dubbo://[::1]:$authrpc/com.bkanent.common.authz.$iface?group=$group&version=1.0&serialization=fastjson2ctor"
            hr_marketing_props+=("$route")
            if [[ "$kind" == inventory ]]; then
                hr_customer_props+=("$route"); hr_listing_props+=("$route"); hr_agent_props+=("$route")
            fi
        done
        for domain in customer listing marketing agent; do
            case "$domain" in customer) port="$customerrpc";; listing) port="$listingrpc";; marketing) port="$marketingrpc";; agent) port="$agentrpc";; esac
            for kind in snapshot prepare ending committed; do
                case "$kind" in
                    snapshot) iface=HrHandoffDomainSnapshotTaskRpc; group=handoff-hr-domain-snapshot-task-isolated-v1;;
                    prepare) iface=HrHandoffDomainPreparePageRpc; group=handoff-hr-domain-prepare-page-isolated-v1;;
                    ending) iface=HrHandoffDomainFinalPageRpc; group=handoff-hr-domain-final-page-isolated-v1;;
                    committed) iface=HrHandoffCommittedPageRpc; group=handoff-hr-committed-page-isolated-v1;;
                esac
                hr_marketing_props+=("--$q.paged-rpc.$kind-$domain=dubbo://[::1]:$port/com.bkanent.common.authz.$iface?group=$group-$domain&version=1.0&serialization=fastjson2ctor")
            done
        done
    fi
    local permission_wire=fastjson2ctor
    # AuthPermission 是既有普通 fastjson2 服务；独立 AuthAuthorization 等合同仍使用 ctor。
    if [[ "${hr_trade_void_probe:-0}" == 1 ]]; then permission_wire=fastjson2; fi
    hr_marketing_rpc+=("-Dcom.bkanent.common.rpc.ListingMasterRpcService=dubbo://[::1]:$listingrpc/com.bkanent.common.rpc.ListingMasterRpcService?serialization=fastjson2ctor"
        "-Dcom.bkanent.common.rpc.AuthPermissionRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.rpc.AuthPermissionRpcService?serialization=$permission_wire")
}
hr_full_rpc(){
    local iface="com.bkanent.common.authz.$1"
    hr_rpc_arg="-D$iface=dubbo://[::1]:$2/$iface?group=$3&version=$4&serialization=fastjson2ctor"
}
hr_full_jvm(){
    local c="$w/hr-full-java"
    "${java_local[@]}" -cp "$c/classes:$c/auth/BOOT-INF/classes:$c/marketing/BOOT-INF/classes:$c/auth/BOOT-INF/lib/*:$c/marketing/BOOT-INF/lib/*" com.bkanent.auth.authorization.PackagedHrFullFixture "$1" "$w"
}
hr_role111_physical_preflight(){
    # 同一受管新库只读 EXPLAIN：提前校验本轮新增证据物理列，不以空计划证明业务通过。
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT first_inquiry_id,first_source_profile_id,first_actor,first_broker,first_store,first_project_proof,first_effective_ms FROM bk_customer.customer_buyer_project_relationship WHERE first_actor=103 ORDER BY first_inquiry_id" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT image_uuid,author_user,author_broker,original_store,base_hash,source_digest FROM bk_marketing.marketing_hr_image_origin WHERE author_user=103 ORDER BY image_uuid" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT e.image_uuid,e.image_revision,e.image_hash FROM bk_marketing.marketing_draft_image_edit e JOIN bk_marketing.marketing_hr_image_origin o ON o.image_uuid=e.image_uuid WHERE o.author_user=103 ORDER BY e.image_uuid,e.image_revision" >/dev/null
    sale_mysql_root bk_customer -e "EXPLAIN SELECT resource_kind,resource_id,original_owner,next_owner,next_broker FROM customer_hr_case_fence WHERE case_ref='00000000-0000-0000-0000-000000000000' AND version_no=1 ORDER BY resource_kind,resource_id" >/dev/null
    sale_mysql_root bk_customer -e "EXPLAIN SELECT p.id,p.owner_user_id,p.broker_id,r.owner_user_id,r.broker_id,r.role_version,r.created_by_user_id,o.store_org_id,o.initial_owner_user_id,o.initial_broker_id FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id JOIN customer_profile_original_store o ON o.profile_id=p.id JOIN customer_hr_case_fence f ON f.resource_kind='PROFILE' AND f.resource_id=p.id AND f.case_ref='00000000-0000-0000-0000-000000000000' AND f.version_no=1 ORDER BY p.id" >/dev/null
    sale_mysql_root bk_customer -e "EXPLAIN SELECT d.first_inquiry_id,d.first_source_profile_id,d.first_actor,d.first_broker,d.first_store,c.current_actor,c.current_broker,c.relation_version FROM customer_buyer_project_relationship d JOIN customer_buyer_project_current c ON c.first_inquiry_id=d.first_inquiry_id JOIN customer_hr_case_fence f ON f.resource_kind='PROJECT' AND f.resource_id=d.first_inquiry_id AND f.case_ref='00000000-0000-0000-0000-000000000000' AND f.version_no=1 ORDER BY d.first_inquiry_id" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT COUNT(*) FROM marketing_hr_private_import_origin WHERE original_author_id=103 AND original_store_id=881" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT phase FROM marketing_hr_case_version WHERE case_ref='00000000-0000-0000-0000-000000000000' AND version_no=1" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT COUNT(*) FROM marketing_hr_case_user_action WHERE case_ref='00000000-0000-0000-0000-000000000000'" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE case_ref='00000000-0000-0000-0000-000000000000'" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT m.image_uuid,m.author_user_id,m.manager_user_id,m.manager_broker_id,m.original_store,m.private_hash,x.member_effect,d.receipt_id FROM bk_marketing.marketing_hr_private_import_manager m JOIN bk_marketing.marketing_hr_bundle_member x ON x.case_ref=m.case_ref AND x.version_no=m.case_version AND x.member_kind='PRIVATE_PNG' AND x.member_id=m.image_uuid AND x.member_effect=m.domain_receipt JOIN bk_marketing.marketing_hr_bundle_claim b ON b.case_ref=m.case_ref AND b.version_no=m.case_version AND b.target_digest=m.target_digest JOIN bk_marketing.marketing_hr_case_domain_receipt d ON d.case_ref=b.case_ref AND d.version_no=b.version_no AND d.domain_name='MARKETING' AND d.effect_name='EFFECTIVE' AND d.receipt_id=b.domain_effect JOIN bk_marketing.marketing_private_image_import i ON i.image_uuid=m.image_uuid AND i.owner_user_id=m.author_user_id AND i.content_hash=m.private_hash WHERE m.case_ref='00000000-0000-0000-0000-000000000000' AND m.case_version=1 AND m.author_user_id=103 AND m.manager_user_id=105 AND m.manager_broker_id=403 AND m.original_store=881 AND x.member_effect IS NOT NULL ORDER BY m.image_uuid" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT m.image_uuid,m.author_user,m.manager_user,m.manager_broker,m.original_store,m.source_version,m.effect_receipt FROM bk_marketing.marketing_hr_direct_source_responsibility m JOIN bk_marketing.marketing_hr_bundle_member x ON x.case_ref=m.case_ref AND x.version_no=m.case_version AND x.member_kind='DIRECT_SOURCE' AND x.member_id=m.image_uuid AND x.member_effect=m.effect_receipt JOIN bk_marketing.marketing_hr_bundle_claim b ON b.case_ref=m.case_ref AND b.version_no=m.case_version JOIN bk_marketing.marketing_hr_case_domain_receipt d ON d.case_ref=b.case_ref AND d.version_no=b.version_no AND d.domain_name='MARKETING' AND d.effect_name='EFFECTIVE' AND d.receipt_id=b.domain_effect WHERE m.case_ref='00000000-0000-0000-0000-000000000000' AND m.case_version=1 AND m.author_user=103 AND m.manager_user=105 AND m.manager_broker=403 AND m.original_store=881 AND m.source_kind='ORIGINAL_DRAFT' AND m.source_revision=2 AND m.publication_id IS NULL AND m.effect_receipt IS NOT NULL ORDER BY m.image_uuid" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT COUNT(*) FROM marketing_draft_image_share" >/dev/null
    sale_mysql_root bk_marketing -e "EXPLAIN SELECT COUNT(*) FROM marketing_draft_image_publication p JOIN marketing_hr_image_origin o ON o.image_uuid=p.image_uuid WHERE o.author_user=103" >/dev/null
    echo CUSTOMER_ROLE111_NATIVE_MANAGED_PHYSICAL_READ_SCHEMA_EXPLAIN_OK
}
hr_full_prepare_native(){
    local c="$w/hr-full-java"
    [[ "$mode" == --source-only && "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 && "$(sale_mysql_root -e 'SELECT @@version')" == 8.4.11 ]]
    printf 'DISPOSABLE_FORMAL_HR_V1\n' > "$w/hr-full-isolated"
    if [[ "${BK_CUSTOMER_ROLE111_NATIVE:-0}" == 1 ]]; then
        [[ "$hr_combined_probe" == 1 && "$hr_repeat_probe" == 0 && "$hr_shared_root_probe" == 0 && "$hr_station_rights_probe" == 0 ]]
        : > "$w/customer-role111-native"
    fi
    if [[ "$hr_role111_capacity" == 1 ]]; then
        hr_role111_physical_preflight
        : > "$w/customer-role111-capacity-native"
        if [[ -f "$w/customer-role111-native" ]]; then
            printf '%s\n' "$(command -v "$java_bin")" > "$w/hr-root-java"
        fi
    fi
    if [[ "$hr_role111_coexist" == 1 ]]; then : > "$w/customer-role111-coexist-native"; fi
    if [[ "${hr_repeat_probe:-0}" == 1 ]]; then : > "$w/hr-full-successor-reuse"; fi
    if [[ "${customer_role17_hr_probe:-0}" == 1 ]]; then
        : > "$w/customer-role17-hr-native"
        if [[ "${customer_role18_hr_probe:-0}" == 1 ]]; then : > "$w/customer-role18-hr-native"; fi
        if [[ "${customer_role110_hr_probe:-0}" == 1 ]]; then : > "$w/customer-role110-hr-native"; fi
        source "$p/packaged-customer-role17-hr-native.sh"
    fi
    if [[ "${hr_repeat_visibility_only:-0}" == 1 ]]; then : > "$w/hr-repeat-visibility-only"; fi
    if [[ "$hr_v2_publication_probe" == 1 ]]; then : > "$w/hr-v2-formal-publication"; fi
    if [[ "${hr_legacy_work_grant_probe:-0}" == 1 ]]; then printf '%s\n' 'ISOLATED_LEGACY_WORK_GRANTS_ONLY' > "$w/hr-legacy-work-grant"; fi
    if [[ "${hr_completed_trade_probe:-0}" == 1 ]]; then printf '%s\n' 'ISOLATED_COMPLETED_TRADE_SOURCE_AND_CONTINUATION' > "$w/hr-completed-trade-continuation"; fi
    if [[ "${hr_internal_case_mq_probe:-0}" == 1 ]]; then printf '%s\n' 'ISOLATED_ORIGINAL_DEPARTMENT_CASE_MQ' > "$w/hr-internal-case-mq"; fi
    if [[ "${hr_internal_case_group_mq_probe:-0}" == 1 ]]; then printf '%s\n' 'ISOLATED_ORIGINAL_DEPARTMENT_GROUP_MQ' > "$w/hr-internal-case-group-mq"; fi
    printf '%s\n' "$mysql_port" > "$w/hr-full-db-port"
    printf '%s\n' "$gwport" > "$w/hr-full-gateway-port"
    # 四库表必须由受管迁移创建；业务触发器和故障注入仍仅安装在本次独立回环库。
    local db
    for db in customer listing agent marketing; do
        [[ "$(sale_mysql_root "bk_$db" < "$root/docker/mysql/checks/$db-hr-case-storage.sql")" == 1 ]]
    done
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema='bk_customer' AND LEFT(trigger_name,9)='chr_life_'")" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_private_scope_fence")" == 0 ]]
    sed -n '/^CREATE TRIGGER /,$p' "$p/fixtures/customer-hr-lifecycle-coverage.sql" | sale_mysql_root bk_customer
    echo HR_FORMAL_MANAGED_PASSIVE_STORAGE_WITH_NO_PRESET_RUNTIME_WRITES_OK
    if [[ "$hr_linked_probe" == 1 ]]; then
        printf 'DISPOSABLE_LINKED_STORE_SAVE_V1\n' > "$w/hr-full-linked"
        if [[ "${hr_store_original_review_probe:-0}" == 1 ]]; then
            printf '%s\n' 'ISOLATED_ORIGINAL_STORE_REVIEW_PENDING_AND_APPROVED' > "$w/hr-original-store-review"
            if [[ "${hr_store_first_image_probe:-0}" == 1 ]]; then
                : > "$w/hr-store-first-image-review"
                printf '%s\n' "$memoryport" > "$w/hr-formal-first-image-memory-port"
            fi
        fi
        if [[ "$hr_combined_probe" == 1 ]]; then printf 'DISPOSABLE_HR_COMBINED_V1\n' > "$w/hr-full-combined"; fi
        if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" != 1 ]]; then
        sale_mysql_root bk_listing <<'SQL'
CREATE TRIGGER hr_test_linked_prepare_rollback BEFORE INSERT ON listing_hr_domain_prepare FOR EACH ROW
 SIGNAL SQLSTATE '45000' SET MYSQL_ERRNO=33927,MESSAGE_TEXT='isolated linked store draft prepare rollback';
SQL
        else
            : > "$w/customer-role111-paged-native"
        fi
    fi
    # 仅建立合成角色与目录；必须通过实际 Auth 维护服务两人复核产生唯一专项授权。
    sale_mysql_root bk_auth <<'SQL'
DELETE FROM auth_org_membership WHERE user_id IN(103,105);
UPDATE auth_org_membership SET org_id=81 WHERE user_id=101 AND org_id=50 AND is_primary=1;
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
  (881,'HR_OLD_QA','合成原店','STORE',50,1881),(882,'HR_OTHER_QA','合成别店','STORE',50,1882);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES(891,'HR_REVIEW_QA','合成独立审部门','DEPARTMENT',50);
INSERT INTO auth_role(id,role_code,role_name) VALUES (212,'HR_SCOPE_REVIEW_QA','合成专项授权审核'),(213,'HR_FINALIZE_QA','合成交接独立审核');
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 212,'pilot-hr-scope-review',password_hash,'合成授权审核','HR_SCOPE_REVIEW_QA',tenant_code,0 FROM user_account WHERE id=103
 UNION ALL SELECT 213,'pilot-hr-custodian',password_hash,'合成业务审核','HR_FINALIZE_QA',tenant_code,0 FROM user_account WHERE id=103
 UNION ALL SELECT 214,'pilot-hr-outsider',password_hash,'合成别店经纪','BROKER',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (212,'ACTIVE'),(213,'ACTIVE'),(214,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (212,212),(213,213),(214,13);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (212,891,1),(213,891,1);
INSERT INTO auth_user_business_identity VALUES(214,'BROKER',414);
INSERT INTO auth_permission(permission_code,domain,operation) VALUES
 ('auth.handoff.finalize.scope.configure','auth','handoff.finalize.scope.configure'),
 ('auth.handoff.finalize.scope.review','auth','handoff.finalize.scope.review'),
 ('marketing.handoff.finalize','marketing','handoff.finalize')
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
INSERT INTO auth_role_permission(role_id,permission_code) VALUES
 (11,'auth.handoff.finalize.scope.configure'),(212,'auth.handoff.finalize.scope.review'),(213,'marketing.handoff.finalize')
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 13,permission_code FROM auth_permission WHERE permission_code='customer.delete.own'
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
SQL
    if [[ "${hr_internal_case_mq_probe:-0}" == 1 ]]; then
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES (892,'HR_MQ_QA','合成原MQ办理部门','DEPARTMENT',50);
INSERT INTO auth_role(id,role_code,role_name) VALUES (227,'HR_MQ_REVIEW_QA','合成图文审核'),(228,'HR_MQ_OPERATOR_QA','合成原MQ办理');
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 227,'pilot-case-mq-review',password_hash,'合成独立图文审核','HR_MQ_REVIEW_QA',tenant_code,0 FROM user_account WHERE id=103
 UNION ALL SELECT 228,'pilot-case-mq-operator',password_hash,'合成原部门办理','HR_MQ_OPERATOR_QA',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (227,'ACTIVE'),(228,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (227,227),(228,228);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (227,892,1),(228,892,1);
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT CASE permission_code WHEN 'marketing.campaign.publish' THEN 228 ELSE 227 END,permission_code
 FROM auth_permission WHERE active=1 AND permission_code IN ('marketing.campaign.publish','marketing.campaign.rights.review');
SQL
        [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_role_permission WHERE role_id IN (227,228)')" == 2 ]]
        sale_mysql_root bk_marketing <<'SQL'
DELIMITER //
CREATE TRIGGER hr_test_original_case_ack_lost BEFORE UPDATE ON marketing_publication_delivery_attempt FOR EACH ROW
BEGIN
    IF NEW.status='ENQUEUED' AND OLD.status='CLAIMED' AND LEFT(OLD.task_id,23)='trade-case-internal-mq:' AND
      EXISTS(SELECT 1 FROM marketing_hr_internal_case_mq_attempt q
       JOIN marketing_hr_internal_case_mq_approval a ON a.decision_id=q.decision_id
       JOIN marketing_hr_internal_case_mq_right r ON a.body_right_id=r.right_id
       WHERE q.attempt_id=OLD.attempt_id AND r.evidence_ref='hr-mq-lost-original-body') THEN
        SIGNAL SQLSTATE '45000' SET MYSQL_ERRNO=33933,MESSAGE_TEXT='isolated colocated original ACK not persisted';
    END IF;
END//
DELIMITER ;
SQL
    fi
    if [[ "${hr_trade_void_probe:-0}" == 1 ]]; then
        printf '%s\n' ISOLATED_COMPLETED_TRADE_VOID_ONLY > "$w/hr-completed-trade-void"
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role(id,role_code,role_name) VALUES (229,'TRADE_VOID_REVIEW_QA','合成独立作废审核');
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 229,'pilot-trade-void-review',password_hash,'合成独立作废审核','TRADE_VOID_REVIEW_QA',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (229,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (229,229);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (229,891,1);
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 11,permission_code FROM auth_permission WHERE active=1 AND permission_code='listing.transfer.void.initiate'
 UNION ALL SELECT 229,permission_code FROM auth_permission WHERE active=1 AND permission_code='listing.transfer.void.confirm'
 UNION ALL SELECT 228,permission_code FROM auth_permission WHERE active=1 AND permission_code='notification.message.read.own';
SQL
        [[ "$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(CONCAT(role_id,':',permission_code) ORDER BY role_id) FROM auth_role_permission WHERE permission_code LIKE 'listing.transfer.void.%'")" == '11:listing.transfer.void.initiate,229:listing.transfer.void.confirm' ]]
    fi
    if [[ "${hr_site_display_probe:-0}" == 1 ]]; then
        : > "$w/hr-site-display"
        local site_target site_epoch
        site_target="$(python3 -c 'import uuid;print(uuid.uuid4())')"
        [[ "$site_target" =~ ^[0-9a-f-]{36}$ ]]
        printf '%s\n' "$site_target" > "$w/hr-site-display-target"
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES (892,'HR_SITE_V2_QA','合成站内原部门','DEPARTMENT',50);
INSERT INTO auth_role(id,role_code,role_name) VALUES (228,'HR_SITE_V2_OPERATOR_QA','合成具名站内操作人');
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 228,'pilot-site-display-operator',password_hash,'合成具名站内操作人','HR_SITE_V2_OPERATOR_QA',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (228,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (228,228);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (228,892,1);
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 228,permission_code FROM auth_permission WHERE active=1 AND permission_code='marketing.campaign.publish';
SQL
        [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_role_permission WHERE role_id=228')" == 1 ]]
        site_epoch="$(sale_mysql_root bk_auth -e 'SELECT credential_epoch FROM auth_user_authorization_state WHERE user_id=228')"
        [[ "$site_epoch" =~ ^[1-9][0-9]*$ ]]
        sale_mysql_root bk_marketing -e "INSERT INTO marketing_independent_text_department_target VALUES ('$site_target',50,892,1,1);
              INSERT INTO marketing_independent_text_department_grant VALUES ('$site_target',228,1,1,$site_epoch,1)"
        # 仅阻断已失权记录末步处置，不能阻断撤权、真实渲染门、日志或HR。
        sale_mysql_root bk_marketing -e "CREATE TRIGGER hr_test_site_disposition_unavailable BEFORE UPDATE ON marketing_v2_publication_site_loss
             FOR EACH ROW SET NEW.withdrawn_ms=IF(NEW.withdrawn_ms IS NULL,NULL,-1)"
    fi
    if [[ "$hr_linked_probe" == 1 ]]; then
        # 仅合成经纪使用目录既有的本人预约权限；不授跨人权限，不改变生产角色。
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 13,permission_code FROM auth_permission WHERE active=1 AND permission_code IN
 ('listing.viewing.appointment.read.own','listing.viewing.appointment.cancel.own')
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
SQL
    fi
    if [[ "$hr_nonempty_probe" == 1 ]]; then
        printf 'DISPOSABLE_FORMAL_APPOINTMENT_CASE_V1\n' > "$w/hr-full-nonempty"
        sale_mysql_root bk_auth <<'SQL'
-- 仅本轮普通合成经纪角色使用已经存在的本人动作，不授 listing.read.all。
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 13,permission_code FROM auth_permission WHERE active=1 AND permission_code IN
 ('customer.inquiry.read.own','customer.inquiry.write.own','customer.viewing.appointment.source.own',
  'listing.viewing.appointment.write.own','listing.viewing.appointment.read.own','listing.viewing.appointment.cancel.own')
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
SQL
        # 合成探针让真正的预约投影 INSERT 之后、整域准备回执 INSERT 之前失败。
        sale_mysql_root bk_listing <<'SQL'
CREATE TRIGGER hr_test_formal_prepare_rollback BEFORE INSERT ON listing_hr_domain_prepare FOR EACH ROW
 SIGNAL SQLSTATE '45000' SET MYSQL_ERRNO=33927,MESSAGE_TEXT='isolated formal handoff prepare rollback';
SQL
    fi
    if [[ "$hr_combined_probe" == 1 ]]; then
        sale_mysql_root bk_auth <<'SQL'
-- 一次性夹具只复用目录已有的本人原动作，独立审核继续使用各自原专项。
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 13,permission_code FROM auth_permission WHERE active=1 AND permission_code IN
 ('customer.inquiry.read.own','customer.inquiry.write.own','customer.viewing.appointment.source.own',
  'listing.viewing.appointment.write.own','listing.signing.write.own','listing.signing.precheck.own',
  'customer.signing.identity.own','customer.identity.attest.own','customer.identity.read.own',
  'listing.transfer.evidence.write.own')
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
SQL
    fi
    if [[ "${sales22_waitlist_probe:-0}" == 1 ]]; then
        : > "$w/sales22-enabled"
        date +%s%3N > "$w/sales22-business-ms"
        # 只给实际原角色本次已有取消/终止能力；不用管理员冒充双方。
        sale_mysql_root bk_auth -e "INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
          SELECT CASE permission_code WHEN 'listing.signing.cancel' THEN 15 ELSE 16 END,permission_code
          FROM auth_permission WHERE active=1 AND permission_code IN ('listing.signing.cancel','listing.transfer.terminate');"
        [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE
            (role_id=15 AND permission_code='listing.signing.cancel') OR (role_id=16 AND permission_code='listing.transfer.terminate')")" == 2 ]]
    fi
    if [[ "$hr_station_rights_probe" == 1 ]]; then
        printf 'DISPOSABLE_HR_STATION_RIGHTS_V1\n' > "$w/hr-full-station-rights"
        if [[ "${hr_derivative_manager_probe:-0}" == 1 ]]; then
            printf 'DISPOSABLE_HR_DIRECT_DERIVATIVE_MANAGER\n' > "$w/hr-direct-derivative-manager"
        fi
        if [[ "${hr_studio_domain_probe:-0}" == 1 ]]; then
            printf 'DISPOSABLE_STUDIO_DOMAIN_APPROVAL\n' > "$w/hr-studio-domain"
            # 复用站内续作的既有本人审核权限；只改本次合成 Auth 夹具，不新增一项正式权限。
            sale_mysql_root bk_auth -e "INSERT INTO auth_role_permission(role_id,permission_code) SELECT 13,permission_code FROM auth_permission WHERE permission_code='marketing.draft.review.own' AND active=1 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code)"
            [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_user_role ur JOIN auth_role_permission rp ON rp.role_id=ur.role_id WHERE ur.user_id=105 AND rp.permission_code='marketing.draft.review.own'")" == 1 ]]
        fi
        if [[ "${hr_dual_pending_probe:-0}" == 1 ]]; then
            printf 'DISPOSABLE_ORIGINAL_DUAL_PENDING_V1\n' > "$w/hr-original-dual-pending"
        fi
        if [[ "${hr_station_precommit_probe:-0}" == 1 ]]; then
            printf 'DISPOSABLE_HR_STATION_PRECOMMIT_V1\n' > "$w/hr-station-precommit-negative"
        fi
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 215,'pilot-hr-upstream',password_hash,'合成原上游作者','BROKER',tenant_code,0 FROM user_account WHERE id=103
 UNION ALL SELECT 216,'pilot-hr-grantee',password_hash,'合成确切受授人','BROKER',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES(215,'ACTIVE'),(216,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (215,13),(216,13);
INSERT INTO auth_user_business_identity VALUES(215,'BROKER',415),(216,'BROKER',416);
SQL
        # 唯一测试底图属于另一原作者，不以 SQL 补原经办人的素材或许可；随后实际站内发布、申请、批准和衍生均走签名业务路由。
        local picture_root="c8cf9f8d-0d81-449c-ad4d-c3e65faa17c0" picture_hash
        picture_hash="$(printf '同案隔离衍生底图' | sha256sum | cut -d' ' -f1)"
        printf '%s %s\n' "$picture_root" "$picture_hash" > "$w/hr-station-root"
        sale_mysql_root bk_marketing <<SQL
INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id) VALUES ('1bff7980-01af-4890-b5c9-a3889508d89a',215);
INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
 VALUES ('1bff7980-01af-4890-b5c9-a3889508d89a','27ca6b97-9ec7-4308-b5c9-83d27312064d','$picture_root',1,'$picture_hash');
SQL
        sale_mysql_root bk_marketing <<'SQL'
CREATE TRIGGER hr_test_committed_direct_once BEFORE UPDATE ON marketing_hr_direct_source_responsibility FOR EACH ROW
 SIGNAL SQLSTATE '45000' SET MYSQL_ERRNO=33928,MESSAGE_TEXT='isolated committed marketing member once';
SQL
    fi
    if [[ "${hr_shared_root_probe:-0}" == 1 ]]; then
        printf '%s\n' 'ISOLATED_SIGNED_HR_SHARED_ROOT' > "$w/hr-shared-root"
        if [[ "${hr_multimember_probe:-0}" == 1 ]]; then printf '%s\n' 'ISOLATED_CASE_MULTIPLE_REAL_ASSETS' > "$w/hr-multimember"; fi
        if [[ "${hr_multi_listings_probe:-0}" == 1 ]]; then printf '%s\n' 'ISOLATED_DISTINCT_ORIGINAL_ACTIVE_LISTINGS' > "$w/hr-multi-listings"; fi
        if [[ "${hr_store_continuation_probe:-0}" == 1 ]]; then
            printf '%s\n' 'ISOLATED_EXACT_STATION_CONTINUATION' > "$w/hr-store-continuation"
            # 只在本一次性原生夹具给已存在本人审核权限；不添目录权限或正式角色。
            sale_mysql_root bk_auth -e "INSERT INTO auth_role_permission(role_id,permission_code) SELECT 13,permission_code FROM auth_permission WHERE permission_code='marketing.draft.review.own' AND active=1 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code)"
            [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_user_role ur JOIN auth_role_permission rp ON rp.role_id=ur.role_id WHERE ur.user_id=105 AND rp.permission_code='marketing.draft.review.own'")" == 1 ]]
        fi
        printf '%s\n' "$(command -v "$java_bin")" > "$w/hr-root-java"
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 216,'pilot-hr-grantee',password_hash,'合成确切受授人','BROKER',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES(216,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (216,13);
INSERT INTO auth_user_business_identity VALUES(216,'BROKER',416);
SQL
    fi
    if [[ "${hr_repeat_probe:-0}" == 1 ]]; then
        # 仅同一轮合成第三经纪，复用既有 Broker 角色；不授房源全读或新的授权点。
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 236,'pilot-hr-repeat-successor',password_hash,'合成下一接手人','BROKER',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES(236,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES(236,13);
INSERT INTO auth_user_business_identity VALUES(236,'BROKER',436);
SQL
    fi
    if [[ "$hr_v2_publication_probe" == 1 ]]; then hr_v2_seed_department_targets; fi
    mkdir -p "$c/auth" "$c/marketing" "$c/classes"
    (cd "$c/auth"; "$jar_bin" xf "$authjar" BOOT-INF/classes BOOT-INF/lib)
    (cd "$c/marketing"; "$jar_bin" xf "$root/marketing-content-service/target/marketing-content-service-1.0.0-SNAPSHOT.jar" BOOT-INF/classes BOOT-INF/lib)
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$c/auth/BOOT-INF/classes:$c/marketing/BOOT-INF/classes:$c/auth/BOOT-INF/lib/*:$c/marketing/BOOT-INF/lib/*" -d "$c/classes" "$p/fixtures/PackagedHrFullFixture.java"
    printf '%s\n' "$mysql_root_pw" > "$w/hr-full-mysql-setup-secret"
    printf '%s\n' "$auth_app_pw" > "$w/hr-full-auth-db-secret"
    hr_full_jvm marketing-ddl
    sale_mysql_root -e "GRANT EXECUTE ON PROCEDURE bk_marketing.marketing_hr_private_scope_guard_read TO 'bk_sale_app'@'127.0.0.1'"
    if [[ "${customer_role11_probe:-0}" == 1 || -f "$w/customer-role111-native" ]]; then
        source "$p/packaged-customer-role11-native.sh"
        customer_role11_pure_role
    fi
    hr_full_jvm scope
    rm -- "$w/hr-full-mysql-setup-secret" "$w/hr-full-auth-db-secret"
}
hr_full_immutable_source(){
    if [[ "$hr_nonempty_probe" == 1 ]]; then
        sale_mysql_root bk_customer -e 'SELECT profile_id,company_id,store_org_id,initial_owner_user_id,initial_broker_id,ingress_binding_sha256 FROM customer_profile_original_store ORDER BY profile_id'
        sale_mysql_root bk_customer -e 'SELECT inquiry_id,company_id,current_store_org_id,actor_user_id,broker_id,receipt_digest FROM customer_inquiry_day_store_origin ORDER BY inquiry_id'
        sale_mysql_root bk_listing -e 'SELECT appointment_id,listing_id,listing_version,actor_user_id,broker_id,inquiry_id,planned_ms,created_ms FROM listing_viewing_appointment ORDER BY appointment_id'
        sale_mysql_root bk_listing -e 'SELECT id,owner_user_id,broker_id,version,status FROM listing_info ORDER BY id'
    else
        sale_mysql_root bk_customer -e 'SELECT id,owner_user_id,broker_id,deleted FROM customer_profile ORDER BY id'
    fi
    sale_mysql_root bk_marketing -e 'SELECT image_uuid,owner_user_id,content_hash FROM marketing_private_image_import ORDER BY image_uuid'
}
verify_packaged_formal_hr(){
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" seed
    if [[ "$hr_nonempty_probe" == 1 ]]; then
        # 候选资产只从真实入口产生；旧见证表空也不写入兼容记录。
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment_day_store_origin')" == 1 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_registration_day_store_origin')" == 1 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_registration_store_origin')" == 0 ]]
        echo "HR_FORMAL_NATIVE_APPOINTMENT_AND_CURRENT_LISTING_PROVENANCE_PRESENT_WITHOUT_LEGACY_ROW_OK"
    fi
    hr_full_immutable_source > "$w/hr-full-source.before"
    hr_full_jvm trigger
    local case_ref version snapshot
    if [[ "$hr_nonempty_probe" == 1 ]]; then
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" prepare-negative
        case_ref="$(cat "$w/hr-full-one-case-ref")"
        [[ "$case_ref" =~ ^[0-9a-f-]{36}$ ]]
        grep -Fq '隔离 Listing 同案事务未落账 sqlState=45000 errno=33927' "$logs/listing.log"
        [[ "$(sale_mysql_root bk_marketing -e "SELECT phase FROM marketing_hr_case_version WHERE case_ref='$case_ref'")" == APPROVED ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE case_ref='$case_ref' AND effect_name='EFFECTIVE'")" == 0 ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE case_ref='$case_ref' AND domain_name='CUSTOMER' AND effect_name='PREPARED_NO_EFFECT'")" == 1 ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_appointment_handler WHERE case_ref='$case_ref'")" == 0 ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_domain_prepare WHERE case_ref='$case_ref'")" == 0 ]]
        [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile p JOIN customer_profile_original_store o ON p.id=o.profile_id WHERE p.deleted=0 AND p.owner_user_id=103 AND p.broker_id=401 AND o.initial_owner_user_id=103")" == 1 ]]
        [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_listing_inquiry WHERE deleted=0 AND owner_user_id=103 AND broker_id=401")" == 1 ]]
        diff -q "$w/hr-full-source.before" <(hr_full_immutable_source)
        echo "HR_FORMAL_NATIVE_ACTIVE_LISTING_PREPARE_FAULT_ROLLBACK_ZERO_DOMAIN_EFFECT_OK"
        local approval_sql initial_approval_sha
        approval_sql="SELECT SHA2(auth_wire,256) FROM marketing_hr_case_user_action WHERE case_ref='$case_ref' AND action_name='INDEPENDENT_REVIEW'"
        initial_approval_sha="$(sale_mysql_root bk_marketing -e "$approval_sql")"
        [[ "$initial_approval_sha" =~ ^[0-9a-f]{64}$ ]]
        sale_mysql_root bk_listing -e "DROP TRIGGER hr_test_formal_prepare_rollback"
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" resume
        [[ "$(sale_mysql_root bk_marketing -e "$approval_sql")" == "$initial_approval_sha" ]]
    else
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" warm
    fi
    case_ref="$(cat "$w/hr-full-one-case-ref")"
    [[ "$case_ref" =~ ^[0-9a-f-]{36}$ ]]
    version="$(python3 -c 'import json,sys; v=json.load(open(sys.argv[1]))["version"]; assert type(v) is int and v>0; print(v)' "$w/hr-full-data")"
    [[ "$version" =~ ^[1-9][0-9]{0,17}$ ]]
    snapshot="SELECT case_ref,version_no,domain_name,effect_name,receipt_id FROM marketing_hr_case_domain_receipt WHERE case_ref='$case_ref' AND version_no=$version ORDER BY domain_name,effect_name"
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(DISTINCT domain_name) FROM marketing_hr_case_domain_receipt WHERE case_ref='$case_ref' AND version_no=$version AND effect_name='EFFECTIVE'")" == 4 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT phase FROM marketing_hr_case_version WHERE case_ref='$case_ref' AND version_no=$version")" == COMPLETE ]]
    diff -q "$w/hr-full-source.before" <(hr_full_immutable_source)
    if [[ "$hr_nonempty_probe" == 1 ]]; then
        [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile p JOIN customer_profile_original_store o ON p.id=o.profile_id WHERE p.deleted=0 AND p.owner_user_id=105 AND p.broker_id=403 AND o.initial_owner_user_id=103 AND o.store_org_id=881")" == 1 ]]
        [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_listing_inquiry i JOIN customer_inquiry_day_store_origin o ON i.id=o.inquiry_id WHERE i.deleted=0 AND i.owner_user_id=105 AND i.broker_id=403 AND o.actor_user_id=103 AND o.current_store_org_id=881")" == 1 ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_appointment_handler WHERE case_ref='$case_ref' AND version_no=$version AND original_actor=103 AND next_actor=105 AND next_broker=403 AND original_store=881 AND effect_id IS NOT NULL")" == 1 ]]
    fi
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_handoff_finalize_scope_grant WHERE reviewer_user_id=213 AND store_org_id=881")" == 1 ]]
    sale_mysql_root bk_marketing -e "$snapshot" > "$w/hr-full-receipts.before"
    stop_packaged_apps
    kill "$redis_pid"
    wait "$redis_pid" || true
    redis_pid=
    [[ ! -e "$w/dump.rdb" && ! -e "$w/appendonlydir" ]]
    restart_sale_mysql
    start_sale_redis cold
    app_stage=-hr-formal-cold
    local a
    for a in auth customer listing marketing memory agent gateway; do launch_packaged_app "$a"; wait_frontend_mq_app_rpc "$a"; done
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" cold
    diff -q "$w/hr-full-receipts.before" <(sale_mysql_root bk_marketing -e "$snapshot")
    diff -q "$w/hr-full-source.before" <(hr_full_immutable_source)
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
    [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_publication_command')" == 0 ]]
    if [[ "$hr_nonempty_probe" == 1 ]]; then
        echo "HR_FORMAL_NATIVE_ACTIVE_ASSETS_CROSS_DOMAIN_COLD_RECEIPT_PARITY_OK"
    else
        echo "HR_FORMAL_NATIVE_ONE_PRIVATE_CROSS_DOMAIN_COLD_RECEIPT_PARITY_OK"
    fi
}
hr_linked_immutable_source(){
    sale_mysql_root -e "SELECT id,owner_user_id,broker_id,version,status FROM bk_listing.listing_info ORDER BY id"
    local original_marketing="" original_agent=""
    # 本轮接手人自有 Studio 验收另验其精确原命令/事件，不混入原交接工作快照。
    if [[ "${hr_studio_domain_probe:-0}" == 1 ]]; then
        original_marketing="WHERE NOT (o.run_id='formal-studio-domain-run' AND o.author_user_id=105)"
        original_agent="WHERE NOT (run_id='formal-studio-domain-run' AND actor_id='105')"
    fi
    if [[ "${hr_store_first_image_probe:-0}" == 1 ]]; then
        original_marketing="WHERE NOT (o.author_user_id=105 AND o.run_id IN ('formal-first-image-generated-owner','formal-first-image-generated-save'))"
        original_agent="WHERE NOT (actor_id='105' AND run_id IN ('formal-first-image-generated-owner','formal-first-image-generated-save'))"
    fi
    sale_mysql_root -e "SELECT d.content_id,d.owner_user_id,d.current_revision,v.content_hash,o.initial_request_digest,o.continuation_digest
        FROM bk_marketing.marketing_workflow_draft d JOIN bk_marketing.marketing_workflow_draft_revision v ON v.content_id=d.content_id
        JOIN bk_marketing.marketing_hr_workflow_save_origin o ON o.content_id=d.content_id AND o.revision_no=v.revision_no
        $original_marketing ORDER BY d.content_id,v.revision_no"
    sale_mysql_root -e "SELECT run_id,actor_id,active_request_id,HEX(SHA2(state_json,256)) FROM bk_agent.agent_supervised_draft_workflow $original_agent ORDER BY run_id"
    if [[ "${hr_store_original_review_probe:-0}" == 1 || "$hr_v2_publication_probe" == 1 ]]; then
        sale_mysql_root -e "SELECT review_task_id,step_kind,content_id,revision_no,content_hash,original_actor,company_id,original_store,original_broker,
            request_digest,receipt_digest,authority_digest,approval_id,decision_approval_id,original_deadline,recorded_at
            FROM bk_marketing.marketing_hr_workflow_review_origin WHERE original_actor=103 ORDER BY review_task_id,step_kind"
        sale_mysql_root -e "SELECT approval_id,content_id,revision_no,owner_user_id,SHA2(confirmed_listing_snapshot_json,256),approved_at
            FROM bk_marketing.marketing_workflow_draft_approval WHERE owner_user_id=103 ORDER BY approval_id"
    fi
    if [[ "${hr_completed_trade_probe:-0}" == 1 ]]; then
        sale_mysql_root -e "SELECT completion_id,listing_id,signing_id,submission_id,actor_user_id,transferred_ms,confirmed_ms,HEX(request_hash)
             FROM bk_listing.listing_transfer_completion ORDER BY completion_id"
        sale_mysql_root -e "SELECT d.draft_id,d.current_revision,r.revision,HEX(r.content_digest),r.basis_ref FROM bk_marketing.marketing_trade_draft d
             JOIN bk_marketing.marketing_trade_draft_revision r ON r.draft_id=d.draft_id AND r.revision=d.current_revision
             WHERE d.actor_user_id=103 ORDER BY d.draft_id"
    fi
    if [[ "$hr_combined_probe" == 1 ]]; then
        sale_mysql_root -e "SELECT image_uuid,owner_user_id,content_hash FROM bk_marketing.marketing_private_image_import ORDER BY image_uuid"
        sale_mysql_root -e "SELECT listing_id,signing_id,submission_id,evidence_revision,actor_user_id,broker_id,HEX(content_digest) FROM bk_listing.listing_transfer_submission WHERE evidence_revision=1 ORDER BY signing_id,submission_id"
        sale_mysql_root -e "SELECT return_id,signing_id,submission_id,actor_user_id,HEX(request_hash) FROM bk_listing.listing_transfer_return WHERE evidence_revision=1 ORDER BY signing_id,submission_id"
        sale_mysql_root -e "SELECT appointment_id,listing_id,actor_user_id,broker_id,planned_ms FROM bk_listing.listing_viewing_appointment"
        sale_mysql_root -e "SELECT profile_id,initial_owner_user_id,initial_broker_id,store_org_id,ingress_binding_sha256 FROM bk_customer.customer_profile_original_store ORDER BY profile_id"
        sale_mysql_root -e "SELECT inquiry_id,actor_user_id,broker_id,current_store_org_id,receipt_digest FROM bk_customer.customer_inquiry_day_store_origin"
        if [[ "$hr_role111_capacity" == 1 ]]; then
            sale_mysql_root -e "SELECT first_inquiry_id,first_source_profile_id,first_actor,first_broker,first_store,first_project_proof,first_effective_ms FROM bk_customer.customer_buyer_project_relationship WHERE first_actor=103 ORDER BY first_inquiry_id"
            if [[ -f "$w/customer-role111-native" ]]; then
                sale_mysql_root -e "SELECT image_uuid,author_user,author_broker,original_store,base_hash,source_digest FROM bk_marketing.marketing_hr_image_origin WHERE author_user=103 ORDER BY image_uuid"
                sale_mysql_root -e "SELECT e.image_uuid,e.image_revision,e.image_hash FROM bk_marketing.marketing_draft_image_edit e JOIN bk_marketing.marketing_hr_image_origin o ON o.image_uuid=e.image_uuid WHERE o.author_user=103 ORDER BY e.image_uuid,e.image_revision"
            fi
        fi
        if [[ "${hr_shared_root_probe:-0}" == 1 ]]; then
            sale_mysql_root -e "SELECT p.image_uuid,p.image_revision,p.image_hash,p.owner_user_id,o.source_digest FROM bk_marketing.marketing_draft_image_publication p JOIN bk_marketing.marketing_hr_image_origin o ON o.image_uuid=p.image_uuid WHERE o.author_user=103 ORDER BY p.image_uuid"
            sale_mysql_root -e "SELECT image_uuid,image_revision,image_hash,owner_user_id,published_at FROM bk_marketing.marketing_draft_image_publication_history WHERE owner_user_id=103 ORDER BY image_uuid,image_revision"
            sale_mysql_root -e "SELECT d.decision_id,d.decided_by,d.outcome,a.source_uuid,a.source_revision,a.source_hash FROM bk_marketing.marketing_derivative_decision d JOIN bk_marketing.marketing_derivative_application a ON a.application_id=d.application_id WHERE d.decided_by=103"
            sale_mysql_root -e "SELECT grant_id,work_uuid,approver_user_id,grantee_user_id,channel,expires_at_ms FROM bk_marketing.marketing_publication_work_grant WHERE approver_user_id=103"
        fi
        if [[ "$hr_station_rights_probe" == 1 ]]; then
            sale_mysql_root -e "SELECT signing_id,draft_id,hold_id,actor_user_id,broker_id,current_store_org_id,receipt_digest FROM bk_listing.listing_signing_single_submission_day_store_origin ORDER BY signing_id"
            if [[ "${hr_dual_pending_probe:-0}" == 1 ]]; then
                sale_mysql_root -e "SELECT c.collaboration_id,c.seller_user_id,c.seller_broker_id,c.buyer_user_id,c.buyer_broker_id,c.company_id,c.created_ms,c.expires_ms,o.signing_id,o.hold_id,o.declaration_digest,o.party_proof_digest,o.receipt_digest FROM bk_listing.listing_signing_collaboration c JOIN bk_listing.listing_signing_collab_registration_day_store_origin o ON o.collaboration_id=c.collaboration_id"
                sale_mysql_root -e "SELECT collaboration_id,collaboration_version,side_name,actor_user_id,broker_id,original_store,confirmed_ms,party_digest,authority_digest FROM bk_listing.listing_hr_collaboration_side ORDER BY collaboration_id,side_name"
            fi
            sale_mysql_root -e "SELECT image_uuid,creator_id,source_uuid,source_revision,source_hash,direct_grant_id,content_hash FROM bk_marketing.marketing_root_derivative_draft WHERE creator_id=103"
            local original_decisions=""
            # 新增现经办决定另从完整同案证据逐项对账，旧决定和素材保持原快照。
            if [[ "${hr_derivative_manager_probe:-0}" == 1 ]]; then original_decisions="AND k.decided_by<>105"; fi
            sale_mysql_root -e "SELECT a.application_id,k.decided_by,k.requested_use FROM bk_marketing.marketing_derivative_application a JOIN (SELECT d.application_id,d.decided_by,a.requested_use FROM bk_marketing.marketing_derivative_decision d JOIN bk_marketing.marketing_derivative_application a ON a.application_id=d.application_id) k ON k.application_id=a.application_id WHERE a.requester_id IN (103,216) $original_decisions ORDER BY a.application_id"
        fi
    fi
}
hr_verify_exact_linked_listings(){
    local ref="$1" version="$2" expected actual
    expected="$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); a,b=d["listing"],d["second_listing"]; assert type(a) is type(b) is int and a>0 and b>0 and a!=b; print(f"{a}:{b}")' "$w/hr-full-data")"
    # 原始双端实际事务、确切本域成员回执及中央同版逐项相交；只返回两个合成挂牌编号，不读取私会话。
    actual="$(sale_mysql_root -e "
        SELECT GROUP_CONCAT(h.listing_id ORDER BY o.run_id SEPARATOR ':')
        FROM bk_listing.listing_hr_registered_property_handler h
        JOIN bk_listing.listing_hr_domain_effect x ON CAST(x.case_ref AS BINARY)=CAST(h.case_ref AS BINARY) AND x.version_no=h.version_no AND CAST(x.target_digest AS BINARY)=CAST(h.target_digest AS BINARY)
        JOIN bk_listing.listing_hr_domain_effect_item li ON CAST(li.domain_effect AS BINARY)=CAST(x.domain_effect AS BINARY)
             AND CAST(li.member_key AS BINARY)=CAST(CONCAT('REGISTERED_PROPERTY:',h.listing_id,':',h.property_ref,':',h.effect_id) AS BINARY)
        JOIN bk_marketing.marketing_hr_case_domain_receipt l ON CAST(l.case_ref AS BINARY)=CAST(h.case_ref AS BINARY) AND l.version_no=h.version_no
             AND l.domain_name='LISTING' AND l.effect_name='EFFECTIVE' AND CAST(l.receipt_id AS BINARY)=CAST(x.domain_effect AS BINARY)
        JOIN bk_marketing.marketing_hr_workflow_save_origin o ON o.listing_id=h.listing_id AND o.author_user_id=h.original_actor AND o.store_org_id=h.original_store
        JOIN bk_marketing.marketing_hr_workflow_save_handler m ON CAST(m.content_id AS BINARY)=CAST(o.content_id AS BINARY) AND m.revision_no=o.revision_no
             AND CAST(m.case_ref AS BINARY)=CAST(h.case_ref AS BINARY) AND m.case_version=h.version_no AND m.effective_receipt IS NOT NULL AND m.receiver_user_id=h.next_actor
        JOIN bk_agent.agent_hr_draft_original_scope a ON CAST(a.run_id AS BINARY)=CAST(o.run_id AS BINARY) AND CAST(a.request_id AS BINARY)=CAST(o.request_id AS BINARY) AND a.listing_id=h.listing_id
             AND a.company_id=o.company_id AND a.original_store=h.original_store AND CAST(a.actor_id AS BINARY)=CAST(CAST(h.original_actor AS CHAR CHARACTER SET ascii) AS BINARY)
        JOIN bk_agent.agent_hr_business_domain_items ai ON CAST(ai.original_run AS BINARY)=CAST(a.run_id AS BINARY) AND CAST(ai.original_request AS BINARY)=CAST(a.request_id AS BINARY)
             AND CAST(ai.case_ref AS BINARY)=CAST(h.case_ref AS BINARY) AND ai.version_no=h.version_no AND ai.family='AGENT_RECOVERY_AND_OTHER_WORK'
        WHERE h.case_ref='$ref' AND h.version_no=$version AND h.original_actor=103 AND h.original_store=881 AND h.next_actor=105
          AND h.effect_id IS NOT NULL AND o.run_id IN ('hr-linked-store-draft','hr-linked-store-draft-second')
        HAVING COUNT(*)=2 AND COUNT(DISTINCT h.listing_id)=2 AND COUNT(DISTINCT o.run_id)=2")"
    [[ "$actual" == "$expected" ]]
}
hr_assert_internal_mq(){
    if [[ "${hr_internal_case_mq_probe:-0}" == 0 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
        return
    fi
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 2 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT GROUP_CONCAT(a.status ORDER BY a.status SEPARATOR ',') FROM marketing_hr_internal_case_mq_attempt q
         JOIN marketing_hr_internal_case_mq_approval d ON q.decision_id=d.decision_id
         JOIN marketing_hr_internal_case_mq_consent c ON c.packet_id=d.packet_id
         JOIN marketing_publication_delivery_attempt a ON a.attempt_id=q.attempt_id AND a.receipt_id=q.receipt_id
         WHERE c.company_id=50 AND c.author_user_id=103 AND c.original_store_id=881 AND c.department_id=892 AND c.operator_user_id=228 AND d.reviewer_id=227
           AND a.actor_user_id=c.operator_user_id AND a.department_id=c.department_id AND a.snapshot_hash=q.facts_hash
           AND a.external_id IS NULL AND a.platform='PUBLICATION_MQ' AND LEFT(a.task_id,23)='trade-case-internal-mq:'
           AND (a.status='CLAIMED' AND a.attempt_version=2 AND a.recorded_at IS NULL OR a.status='ENQUEUED' AND a.attempt_version=3)")" == CLAIMED,ENQUEUED ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_campaign_account')" == 0 ]]
    if [[ "${hr_internal_case_group_mq_probe:-0}" == 1 ]]; then
        # 计算原稿物理全组记录，不先按原组号过滤，避免漏掉同稿意外追加的组。
        [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT(COUNT(*),':',COALESCE(SUM(
             g.group_id=c.packet_id AND g.revision=c.draft_revision AND g.actor_user_id=c.author_user_id
             AND CAST(LOWER(HEX(g.group_hash)) AS BINARY)=CAST(c.frozen_hash AS BINARY)),0))
             FROM marketing_hr_internal_case_mq_consent c
             JOIN marketing_trade_image_group_evidence g ON g.draft_id=c.draft_id
             WHERE c.company_id=50 AND c.original_store_id=881 AND c.author_user_id=103 AND c.department_id=892
               AND c.operator_user_id=228 AND c.group_reviewer_id=227")" == 1:1 ]]
        printf '%s\n' 'HR_MQ_ORIGINAL_ORDER_GROUP_MYSQL_ONE_PHYSICAL_ORIGINAL_OK'
    fi
    "${mq_java[@]}" "$p/PackagedHrInternalCaseMqBrokerRead.java" "$namesrv" "$topic" "$w/hr-case-mq-proof.json"
}

hr_legacy_work_grant_marketing(){
    local stage="$1" origins="$2" grants="$3" arg master_arg=0 origin_arg=0 grant_arg=0
    local -a selected=()
    [[ "$origins" =~ ^(true|false)$ && "$grants" =~ ^(true|false)$ ]]
    # 只替换本次一次性 Marketing 的两项开关；已登记的正常/冷启参数保持原样。
    for arg in "${packaged_marketing_argv[@]}"; do
        case "$arg" in
            --handoff.hr-rehearsal.enabled=true)
                # 不带原来源生产者的旧路径阶段不注册四域；不动本次其余 JVM 和正式参数。
                selected+=("--handoff.hr-rehearsal.enabled=$origins"); master_arg=$((master_arg+1));;
            --handoff.hr-rehearsal.media-origin-enabled=true)
                selected+=("--handoff.hr-rehearsal.media-origin-enabled=$origins"); origin_arg=$((origin_arg+1));;
            --marketing.publication.work-grant.enabled=true)
                selected+=("--marketing.publication.work-grant.enabled=$grants"); grant_arg=$((grant_arg+1));;
            *) selected+=("$arg");;
        esac
    done
    [[ "$master_arg:$origin_arg:$grant_arg" == 1:1:1 ]]
    stop_packaged_apps marketing
    local -a packaged_marketing_argv=("${selected[@]}")
    local app_stage="-workgrant-$stage"
    launch_packaged_app marketing
    wait_frontend_mq_app_rpc marketing
}

hr_legacy_work_grant_snapshot(){
    local root child unrecorded unknown request batch item child_pub child_app unknown_app original finite distinct
    # 状态只含本轮合成 UUID；插入 SQL 前按标准格式验证全部文本。
    read -r root child unrecorded unknown request batch item child_pub child_app unknown_app original finite distinct < <(
        python3 - "$w/legacy-work-grant-state.json" <<'PY'
import json,sys,uuid
x=json.load(open(sys.argv[1]))
ids=[x['root']['id'],x['child']['id'],x['unrecorded']['id'],x['unknown']['id'],x['originalRequest'],
     x['root']['batch'],x['root']['item'],x['child']['publication'],x['child']['app'],x['unknown']['app'],
     x['original'],x['finite'],x['distinct']]
assert all(str(uuid.UUID(i))==i for i in ids) and len(set(ids))==len(ids)
print(*ids)
PY
    )
    [[ -n "$distinct" ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_publication_original_authority WHERE work_uuid IN ('$root','$child','$unrecorded','$unknown')")" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_image_origin WHERE image_uuid IN ('$root','$child','$unrecorded','$unknown')")" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_image_origin o
         JOIN marketing_hr_image_batch_origin b ON b.batch_id=o.producer_ref AND b.company_id=o.company_id AND b.original_store=o.original_store
             AND b.author_user=o.author_user AND b.author_broker=o.author_broker
         JOIN marketing_draft_image_success s ON s.image_uuid=o.image_uuid AND s.batch_id=b.batch_id AND s.image_hash=o.base_hash
         WHERE o.image_uuid='$root' AND b.batch_id='$batch' AND s.item_id='$item' AND s.image_revision=1
           AND o.kind='ORIGINAL' AND o.company_id=50 AND o.original_store=881 AND o.author_user=216")" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_derivative_application_origin
        WHERE application_id IN ('$child_app','$unknown_app')")" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_derivative_application_origin o
        JOIN marketing_derivative_application a ON a.application_id=o.application_id AND a.requester_id=o.requester_id
        JOIN marketing_derivative_decision d ON d.application_id=a.application_id AND d.outcome='APPROVE' AND d.decided_by=216
        JOIN marketing_derivative_root_grant g ON g.decision_id=d.decision_id
        JOIN marketing_root_derivative_draft n ON n.direct_grant_id=g.grant_id AND n.creator_id=o.requester_id
          AND n.source_uuid=a.source_uuid AND n.source_revision=a.source_revision AND n.source_hash=a.source_hash
        JOIN marketing_root_derivative_publication p ON p.image_uuid=n.image_uuid AND p.content_hash=n.content_hash
        WHERE o.application_id='$child_app' AND o.requester_id=105 AND o.company_id=50 AND o.org_store_id=881
          AND a.source_uuid='$unrecorded' AND n.image_uuid='$child' AND p.publication_id='$child_pub'")" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_draft_image_publication_history p
         JOIN marketing_draft_image_success s ON s.image_uuid=p.image_uuid AND s.image_revision=p.image_revision AND s.image_hash=p.image_hash
         WHERE p.image_uuid='$root' AND p.owner_user_id=216 AND p.image_revision=1")" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_publication_work_grant WHERE work_uuid IN ('$root','$child','$unrecorded','$unknown')")" == 3 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_publication_work_grant g
         JOIN marketing_publication_work_grant_proof p ON p.grant_id=g.grant_id AND p.company_id=g.company_id AND p.granted_by_user_id=g.approver_user_id
         WHERE g.company_id=50 AND g.channel='XIAOHONGSHU' AND ((g.work_uuid='$root' AND g.approver_user_id=216 AND g.grantee_user_id=105
           AND CAST(p.grant_source_ref AS BINARY)=CAST('$batch/$item' AS BINARY) AND (
             g.grant_id='$original' AND p.request_uuid='$request' AND g.expires_at_ms IS NULL AND g.revoked_at_ms=p.revoked_at_ms AND p.revoked_by_user_id=216
             OR g.grant_id='$finite' AND g.expires_at_ms>g.granted_at_ms AND g.revoked_at_ms IS NULL ))
           OR (g.work_uuid='$child' AND g.grant_id='$distinct' AND g.approver_user_id=105 AND g.grantee_user_id=216
             AND CAST(p.grant_source_ref AS BINARY)=CAST('$child_pub' AS BINARY) AND g.revoked_at_ms IS NULL))")" == 3 ]]
    # 暖冷逐字段比对该批新授权及两件旧作品确切版，不能以总条数替代历史。
    sale_mysql_root bk_marketing -e "SELECT g.grant_id,g.work_uuid,g.approver_user_id,g.grantee_user_id,g.channel,g.granted_at_ms,
        g.expires_at_ms,g.revoked_at_ms,p.request_uuid,p.grant_source_ref,p.revoked_by_user_id,p.revoke_source_ref
        FROM marketing_publication_work_grant g JOIN marketing_publication_work_grant_proof p ON p.grant_id=g.grant_id
        WHERE g.grant_id IN ('$original','$finite','$distinct') ORDER BY g.grant_id"
    sale_mysql_root bk_marketing -e "SELECT image_uuid,image_revision,image_hash,owner_user_id,published_at FROM marketing_draft_image_publication
        WHERE image_uuid IN ('$root','$unrecorded') ORDER BY image_uuid"
    sale_mysql_root bk_marketing -e "SELECT image_uuid,image_revision,image_hash,owner_user_id,published_at FROM marketing_draft_image_publication_history
        WHERE image_uuid IN ('$root','$unrecorded') ORDER BY image_uuid,image_revision"
    sale_mysql_root bk_marketing -e "SELECT p.publication_id,p.image_uuid,p.content_hash,p.published_at,d.creator_id,d.source_uuid,d.source_revision,d.source_hash,d.direct_grant_id
        FROM marketing_root_derivative_publication p JOIN marketing_root_derivative_draft d ON d.image_uuid=p.image_uuid
        WHERE p.image_uuid IN ('$child','$unknown') ORDER BY p.image_uuid"
}

hr_legacy_work_grant_warm(){
    hr_legacy_work_grant_marketing unrecorded false false
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" workgrant-legacy-unrecorded
    hr_legacy_work_grant_marketing attested true false
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" workgrant-legacy-attested
    hr_legacy_work_grant_marketing active true true
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" workgrant-legacy-warm
    hr_legacy_work_grant_snapshot > "$w/workgrant-legacy.before"
    echo WORK_GRANT_NATIVE_PHYSICAL_OLD_EVIDENCE_AND_NO_BACKFILL_OK
}

# 只记录隔离 6.5 尾部的计数，不记录请求、编号或正文。
hr_site_tail_count(){
    local label="$1" expected="$2" actual="$3"
    if [[ "${site_count:-0}" == 1 ]]; then
        printf 'HR_V2_SITE_TAIL %s expected=%s actual=%s\n' "$label" "$expected" "${actual:-missing}" >&2
    fi
    [[ "$actual" == "$expected" ]]
}

sales22_original_order_ids(){
    python3 -c 'import json,sys,uuid
root=json.load(open(sys.argv[1]))["candidate_origin"]
x,y=(item["original"]["waitlistId"] for item in (root,root["reserved"]))
assert str(uuid.UUID(x))==x and str(uuid.UUID(y))==y and x!=y
print(x,y)' "$w/hr-full-data"
}
sales22_waitlist_snapshot(){
    local order reserved state_fields='stage,version_no,'
    if [[ "${1:-current}" == immutable ]]; then state_fields=''; fi
    read -r order reserved < <(sales22_original_order_ids)
    [[ "$order" =~ ^[0-9a-f-]{36}$ && "$reserved" =~ ^[0-9a-f-]{36}$ ]]
    sale_mysql_root bk_listing -e "SELECT SHA2(CONCAT_WS(':',waitlist_id,listing_id,sale_review_id,queue_sequence,company_id,original_store,
        listing_version,buyer_profile,seller_profile,original_actor,original_broker,intake_origin,intake_digest,${state_fields}
        COALESCE(promotion_id,'-'),COALESCE(promotion_trigger_id,'-'),COALESCE(promoted_ms,0),COALESCE(expires_ms,0)),256)
          FROM listing_signing_waitlist_entry WHERE waitlist_id IN ('$order','$reserved') AND original_actor=103 AND original_store=881
          ORDER BY waitlist_id;
        SELECT SHA2(CONCAT_WS(':',c.cancellation_id,c.listing_id,c.signing_id,c.released_hold_id,c.actor_user_id,c.request_id,
             HEX(c.request_hash),SHA2(c.reason,256),c.revision_before,c.revision_after,c.cancelled_ms,r.status,r.registration_revision,
             r.actor_user_id,r.initial_hold_id,HEX(r.request_hash),r.draft_id,o.receipt_digest),256)
          FROM listing_signing_waitlist_entry q
          JOIN listing_signing_cancellation c ON c.cancellation_id=q.promotion_trigger_id AND c.listing_id=q.listing_id
          JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.released_hold_id
          JOIN listing_signing_single_submission_day_store_origin o ON o.signing_id=r.signing_id AND o.draft_id=r.draft_id
          WHERE q.waitlist_id='$reserved' AND r.actor_user_id=214 AND o.current_store_org_id=882;
        SELECT SHA2(CONCAT_WS(':',c.collaboration_id,c.listing_id,c.listing_version,c.seller_profile_id,c.seller_user_id,c.buyer_user_id,
             c.seller_broker_id,c.buyer_broker_id,c.request_id,c.created_ms,c.expires_ms,
             s.seller_profile_id,s.seller_attestation_id,s.seller_identity_revision,s.request_id,s.confirmed_ms,
             b.buyer_profile_id,b.buyer_attestation_id,b.buyer_identity_revision,b.request_id,b.confirmed_ms),256)
          FROM listing_signing_waitlist_entry q
          JOIN listing_signing_collaboration c ON c.collaboration_id=q.intake_origin AND c.listing_id=q.listing_id
          JOIN listing_signing_seller_confirmation s ON s.collaboration_id=c.collaboration_id AND s.seller_user_id=c.seller_user_id
          JOIN listing_signing_buyer_confirmation b ON b.collaboration_id=c.collaboration_id AND b.buyer_user_id=c.buyer_user_id
          WHERE q.waitlist_id='$reserved' AND c.buyer_user_id=103 AND c.seller_user_id=214;"
}
compare_waitlist_hr_exact(){
    local first="$1" second="$2" order reserved
    read -r order reserved < <(sales22_original_order_ids)
    local expected_stage=RESERVED
    if [[ "$hr_role111_coexist" == 1 ]]; then
        diff -q "$w/sales22-original-immutable.before" <(sales22_waitlist_snapshot immutable)
        diff -q "$w/sales22-B-confirmed.before-second" <(sales22_waitlist_snapshot)
        expected_stage=CONFIRMED
    else
        diff -q "$w/sales22-original-order.before" <(sales22_waitlist_snapshot)
    fi
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_waitlist_handler h JOIN listing_hr_domain_effect e
        ON e.case_ref=h.case_ref AND e.version_no=h.version_no AND e.target_digest=h.target_digest
        JOIN listing_hr_domain_effect_item i ON i.domain_effect=e.domain_effect
          AND CAST(i.member_key AS BINARY)=CAST(CONCAT('SIGNING_WAITLIST:',h.listing_id,':',h.waitlist_id,':',h.effect_id) AS BINARY)
        WHERE h.waitlist_id IN ('$order','$reserved') AND h.original_store=881 AND
          ((h.case_ref='$first' AND h.previous_actor=103 AND h.next_actor=105)
            OR (h.case_ref='$second' AND h.previous_actor=105 AND h.next_actor=236))")" == 4 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_waitlist_entry e
        JOIN listing_signing_cancellation c ON c.cancellation_id=e.promotion_trigger_id AND c.listing_id=e.listing_id
        JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.released_hold_id
        WHERE e.waitlist_id='$reserved' AND e.stage='$expected_stage' AND e.expires_ms=e.promoted_ms+259200000
          AND e.signing_id IS NULL AND r.status='CANCELLED' AND r.registration_revision=c.revision_after
          AND NOT EXISTS(SELECT 1 FROM listing_signing_primary_hold h WHERE h.listing_id=e.listing_id)")" == 1 ]]
    echo SALES22_NATIVE_TWO_FORMAL_CASES_ORIGINAL_ORDER_POSITION_STORE_AND_EXACT_EFFECT_UNCHANGED_OK
    echo SALES22_NATIVE_TWO_FORMAL_CASES_ORIGINAL_72H_HOLD_AND_CANCELLED_PRIMARY_BYTES_UNCHANGED_OK
}
verify_sales22_handoff_confirm_only(){
    local order reserved confirm_actor=236
    if [[ "$hr_role111_coexist" == 1 ]]; then confirm_actor=105; fi
    read -r order reserved < <(sales22_original_order_ids)
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_waitlist_entry e
        WHERE e.waitlist_id='$reserved' AND e.stage='CONFIRMED' AND e.confirmed_by=$confirm_actor AND e.confirmed_ms<e.expires_ms
          AND e.expires_ms=e.promoted_ms+259200000 AND e.signing_id IS NULL
          AND NOT EXISTS(SELECT 1 FROM listing_signing_primary_hold h WHERE h.listing_id=e.listing_id)")" == 1 ]]
    if [[ "$hr_role111_coexist" == 1 ]]; then echo CUSTOMER_ROLE111_NATIVE_PHYSICAL_B_CONFIRMATION_C_NO_RECONFIRM_OK
    else echo SALES22_NATIVE_PHYSICAL_C_CONFIRMATION_WITHOUT_CONTRACT_OR_FAKE_PRIMARY_OK; fi
}
verify_sales22_real_physical(){
    local confirm_actor=236
    if [[ "$hr_role111_coexist" == 1 ]]; then confirm_actor=105; fi
    local listing first expired registered tail signed hold done dual dual_signed dual_hold approved today_appt next_appt unrelated_appt fresh_collaboration
    read -r listing first expired registered tail signed hold done dual dual_signed dual_hold approved today_appt next_appt unrelated_appt fresh_collaboration < <(python3 -c '
import json,sys,uuid
x=json.load(open(sys.argv[1]))
assert type(x["listing"]) is int and 0<x["listing"]<10**17
keys=("first","expired","registered","tail","signed","hold","completed","dual","dual_signed","dual_hold",
      "approved","today_appt","next_appt","unrelated_appt","fresh_collaboration")
assert all(str(uuid.UUID(x[k]))==x[k] for k in keys)
print(x["listing"],*(x[k] for k in keys))' "$w/sales22-native-final.json")
    [[ "$listing" =~ ^[1-9][0-9]{0,16}$ && "$dual_hold" =~ ^[0-9a-f-]{36}$ ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_waitlist_entry e WHERE e.listing_id=$listing AND
         ((waitlist_id='$first' AND stage='LEFT') OR (waitlist_id='$expired' AND stage='EXPIRED' AND expires_ms=promoted_ms+259200000)
          OR (waitlist_id='$registered' AND stage='REGISTERED' AND signing_id='$signed' AND promotion_id='$hold' AND confirmed_ms<expires_ms)
          OR (waitlist_id='$tail' AND stage='SEALED'))")" == 4 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_waitlist_entry e
         JOIN listing_signing_primary_hold h ON h.listing_id=e.listing_id AND h.hold_id=e.promotion_id AND h.signing_id=e.signing_id
         JOIN listing_signing_registration s ON s.signing_id=h.signing_id AND s.initial_hold_id=h.hold_id
         WHERE (e.waitlist_id='$registered' AND e.signing_id='$signed' AND e.promotion_id='$hold')
            OR (e.waitlist_id='$dual' AND e.signing_id='$dual_signed' AND e.promotion_id='$dual_hold')")" == 2 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_waitlist_cycle c
        JOIN listing_transfer_completion t ON t.completion_id=c.completion_id AND t.listing_id=c.listing_id
        WHERE c.listing_id=$listing AND c.completion_id='$done' AND t.signing_id='$signed'")" == 1 ]]
    local notice_sql station_receipts i
    notice_sql="SELECT COUNT(*) FROM listing_signing_waitlist_notice n
        JOIN bk_notification.notification_record m ON m.id=n.notice_receipt AND m.recipient_user_id=n.recipient_id
           AND CAST(m.idempotency_key AS BINARY)=CAST(n.notice_key AS BINARY) AND m.channel='STATION'
           AND m.receiver_address IS NULL AND m.external_webhook IS NULL AND m.send_status='SENT'
        WHERE (n.waitlist_id='$tail' AND n.event_type='COMPLETED' AND n.event_id='$done')
           OR (n.waitlist_id='$expired' AND n.event_type='PROMOTED')"
    # 先看见站内消息时回执可能尚在返回 Listing，只核同两条物理回执，不再次发消息。
    for ((i=0;i<20;i++)); do
        station_receipts=$(sale_mysql_root bk_listing -e "$notice_sql")
        [[ "$station_receipts" == 2 ]] && break
        [[ "$station_receipts" == 0 || "$station_receipts" == 1 ]] || return 1
        sleep .25
    done
    [[ "$station_receipts" == 2 ]] || { printf 'SALES22_TAIL_WAITLIST_STATION_RECEIPTS observed=%s expected=2\n' "$station_receipts" >&2; return 1; }
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_waitlist_entry e
        JOIN listing_signing_collaboration_registration o ON o.signing_id=e.signing_id AND o.collaboration_version=1
        JOIN listing_signing_registration r ON r.signing_id=o.signing_id AND r.initial_hold_id=e.promotion_id
          AND r.buyer_attestation_id=e.buyer_attestation AND r.buyer_identity_revision=e.buyer_identity_version
          AND r.seller_attestation_id=e.seller_attestation AND r.seller_identity_revision=e.seller_identity_version
        JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=e.listing_id
          AND d.buyer_profile_id=e.buyer_profile AND d.seller_profile_id=e.seller_profile
        JOIN listing_signing_collaboration c ON c.collaboration_id=o.collaboration_id AND c.listing_id=e.listing_id
          AND c.seller_user_id=r.actor_user_id AND c.company_id=r.registered_company_id
        JOIN listing_signing_buyer_confirmation b ON b.collaboration_id=c.collaboration_id
          AND b.collaboration_version=1 AND b.buyer_user_id=c.buyer_user_id AND b.buyer_profile_id=e.buyer_profile
          AND b.buyer_attestation_id=e.buyer_attestation AND b.buyer_identity_revision=e.buyer_identity_version
        JOIN listing_signing_seller_confirmation s ON s.collaboration_id=c.collaboration_id
          AND s.collaboration_version=1 AND s.seller_user_id=c.seller_user_id AND s.seller_profile_id=e.seller_profile
          AND s.seller_attestation_id=e.seller_attestation AND s.seller_identity_revision=e.seller_identity_version
        WHERE e.waitlist_id='$dual' AND e.stage='REGISTERED' AND e.original_actor=103 AND e.confirmed_by=$confirm_actor
          AND e.original_store=881 AND e.expires_ms=e.promoted_ms+259200000 AND e.confirmed_ms<e.expires_ms
          AND c.collaboration_id='$fresh_collaboration' AND c.collaboration_id<>e.intake_origin
          AND c.buyer_user_id=236 AND c.seller_user_id=214 AND e.seller_actor=214 AND e.promotion_id='$dual_hold'
          AND EXISTS (SELECT 1 FROM listing_signing_collaboration old WHERE old.collaboration_id=e.intake_origin
                      AND old.buyer_user_id=103 AND old.seller_user_id=214 AND old.listing_id=e.listing_id)")" == 1 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_appointment_cancellation a
        JOIN bk_notification.notification_record m ON m.id=a.notice_receipt_id AND m.recipient_user_id=a.appointment_actor_user_id
          AND CAST(m.idempotency_key AS BINARY)=CAST(CONCAT('listing-appointment-cancel:',a.source_type,':',a.appointment_id,':',a.appointment_actor_user_id) AS BINARY)
          AND m.channel='STATION' AND m.scene_code='LISTING_APPOINTMENT_CANCELLED_BY_SIGNING'
          AND m.receiver_address IS NULL AND m.external_webhook IS NULL AND m.send_status='SENT'
        WHERE a.approval_id='$approved' AND a.appointment_id='$next_appt' AND a.listing_id=$listing
          AND a.source_type='FORMAL' AND a.notice_status='DELIVERED' AND a.planned_ms>=a.cutoff_ms")" == 1 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_appointment_cancellation
        WHERE approval_id='$approved' OR appointment_id IN ('$today_appt','$next_appt','$unrelated_appt')")" == 1 ]]
    diff -q <(tail -n 2 "$w/sales22-original-order.before") <(sales22_waitlist_snapshot | tail -n 2)
    echo SALES22_NATIVE_PHYSICAL_TWO_REAL_PROMOTION_CONTRACTS_ORIGINAL_CYCLE_ONE_STATION_PER_NOTICE_OK
}

# 新版大案只等原一次人审后的后台真页；原同步回滚脚本仍由默认分支独立验证。
hr_paged_wait_case(){
    local ref=$1 version=$2 accept=$3 approve=$4 end=$((SECONDS+600)) previous= state
    [[ "$ref" =~ ^[0-9a-f-]{36}$ && "$version" =~ ^[1-9][0-9]{0,17}$ && "$accept" =~ ^[0-9a-f-]{36}$ && "$approve" =~ ^[0-9a-f-]{36}$ ]]
    while (( SECONDS < end )); do
        state=$(sale_mysql_root bk_marketing -e "SELECT CONCAT(v.phase,':',
          (SELECT COUNT(*) FROM marketing_hr_case_review_pending p WHERE p.case_ref=v.case_ref AND p.version_no=v.version_no AND p.request_id='$approve' AND p.status IN ('PENDING','VERIFIED')),':',
          (SELECT COUNT(*) FROM marketing_hr_case_user_action a WHERE a.case_ref=v.case_ref AND a.version_no=v.version_no AND a.action_name='RECIPIENT_ACCEPT' AND a.request_id='$accept'),':',
          (SELECT COUNT(*) FROM marketing_hr_case_user_action a WHERE a.case_ref=v.case_ref AND a.version_no=v.version_no AND a.action_name='INDEPENDENT_REVIEW' AND a.request_id='$approve'),':',
          (SELECT COUNT(*) FROM marketing_hr_case_user_action a WHERE a.case_ref=v.case_ref AND a.version_no=v.version_no AND a.action_name='ACTIVATE'),':',
          (SELECT COUNT(*) FROM marketing_hr_case_domain_receipt r WHERE r.case_ref=v.case_ref AND r.version_no=v.version_no AND r.effect_name='PREPARED_NO_EFFECT'),':',
          (SELECT COUNT(*) FROM marketing_hr_case_domain_receipt r WHERE r.case_ref=v.case_ref AND r.version_no=v.version_no AND r.effect_name='EFFECTIVE'),':',
          (SELECT COUNT(*) FROM marketing_hr_case_batch_progress p WHERE p.case_ref=v.case_ref AND p.version_no=v.version_no),':',
          (SELECT COUNT(*) FROM marketing_hr_case_final_progress p WHERE p.case_ref=v.case_ref AND p.version_no=v.version_no),':',
          (SELECT COUNT(*) FROM marketing_hr_case_committed_progress p WHERE p.case_ref=v.case_ref AND p.version_no=v.version_no))
          FROM marketing_hr_case_version v WHERE v.case_ref='$ref' AND v.version_no=$version")
        if [[ "$state" != "$previous" ]]; then
            [[ "$state" =~ ^(ACCEPTED|APPROVED|APPLYING|COMPLETE|REJECTED|STALE)(:[0-9]+){9}$ ]] || return 1
            printf 'HR_PAGED_NATIVE_ORIGINAL_ACTIONS_AND_PAGE_COUNTS %s
' "$state"
            previous=$state
        fi
        case "$state" in
            ACCEPTED:1:1:0:0:0:0:0:0:0|APPROVED:1:1:1:0:0:0:*:*:0|APPLYING:1:1:1:1:4:[0-3]:*) ;;
            COMPLETE:1:1:1:1:4:4:*) return 0 ;;
            *) return 1 ;;
        esac
        sleep .5
    done
    return 1
}
hr_paged_exact_case(){
    local ref=$1 version=$2 expected=$3 prior=$4 actor=$5 broker=$6 revision=$7 db domain
    [[ "$ref" =~ ^[0-9a-f-]{36}$ && "$version" =~ ^[1-9][0-9]{0,17}$ ]]
    hr_capacity111_assert_case "$ref" "$version" "$prior" "$actor" "$broker" "$revision"
    for db in customer listing marketing agent; do
        domain=$(tr '[:lower:]' '[:upper:]' <<< "$db")
        sale_mysql_root "bk_$db" -e "SELECT m.item_ref,m.item_version FROM hr_committed_member m JOIN hr_committed_scope s ON s.case_ref=m.case_ref AND s.version_no=m.version_no
          WHERE m.case_ref='$ref' AND m.version_no=$version AND s.domain_name='$domain' AND s.recipient_broker=$broker AND s.effect_receipt IS NOT NULL ORDER BY m.item_ref" > "$w/paged-members-$db"
        sale_mysql_root "bk_$db" -e "SELECT s.domain_name,s.item_count,s.page_count,s.effect_receipt,s.prepared_receipt
          FROM hr_committed_scope s WHERE s.case_ref='$ref' AND s.version_no=$version AND s.effect_receipt IS NOT NULL
          AND s.recipient_broker=$broker AND s.page_count=(SELECT COUNT(*) FROM hr_committed_page m WHERE m.case_ref=s.case_ref AND m.version_no=s.version_no)
          AND s.item_count=(SELECT COUNT(*) FROM hr_committed_member m WHERE m.case_ref=s.case_ref AND m.version_no=s.version_no)" > "$w/paged-scope-$db"
    done
    sale_mysql_root bk_marketing -e "SELECT domain_name,effect_name,receipt_id FROM marketing_hr_case_domain_receipt
      WHERE case_ref='$ref' AND version_no=$version ORDER BY domain_name,effect_name" > "$w/paged-central-receipts"
    sale_mysql_root bk_marketing -e "SELECT domain_name,COUNT(*) FROM marketing_hr_case_committed_progress
      WHERE case_ref='$ref' AND version_no=$version GROUP BY domain_name ORDER BY domain_name" > "$w/paged-central-pages"
    python3 - "$w" "$expected" <<'PY_PAGED'
import json,sys
from pathlib import Path
base=Path(sys.argv[1]); expected=json.loads(Path(sys.argv[2]).read_text())['pagedManifestItems']
families={x['itemRef']:(x['family'].split('_',1)[0],x['versionDigest']) for x in expected}
assert len(families)==len(expected)>256
assert sum(d=='CUSTOMER' for d,_ in families.values())>64
actual={}; receipts={}; pages={}
for db in ('customer','listing','marketing','agent'):
    domain=db.upper()
    scope=(base/f'paged-scope-{db}').read_text().splitlines();assert len(scope)==1
    d,n,p,e,prep=scope[0].split('\t');assert d==domain and len(e)==len(prep)==64
    rows=(base/f'paged-members-{db}').read_text().splitlines()
    assert len(rows)==int(n) and int(p)>0
    pages[domain]=int(p)
    receipts[(domain,'EFFECTIVE')]=e;receipts[(domain,'PREPARED_NO_EFFECT')]=prep
    for row in rows:
        item,version=row.split('\t');assert item not in actual
        actual[item]=(domain,version)
assert actual==families
assert {(d,k):r for d,k,r in (x.split('\t') for x in (base/'paged-central-receipts').read_text().splitlines())}==receipts
assert len(receipts)==8
assert {d:int(n) for d,n in (x.split('\t') for x in (base/'paged-central-pages').read_text().splitlines())}==pages
print('HR_PAGED_NATIVE_ALL_EXACT_ORIGINAL_MANIFEST_MEMBERS_AND_FOUR_DOMAIN_RECEIPTS_OK',flush=True)
PY_PAGED
}
hr_paged_role111_normal(){
    local ref version accept approve
    ref=$(cat "$w/hr-full-one-case-ref")
    local submit_status
    if python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" paged-start; then
        : # 原实际待核回执。
    else
        submit_status=$?
        [[ "$submit_status" == 78 ]] || return "$submit_status"
        # 仅观察这一原键是否实际受理；未证已接单即失败，不重发。
    fi
    read -r version accept approve < <(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(d["version"],d["accept"],d["approve"])' "$w/hr-full-data")
    hr_paged_wait_case "$ref" "$version" "$accept" "$approve"
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" resume
    hr_paged_exact_case "$ref" "$version" "$w/hr-full-data" 103 105 403 2
    diff -q "$w/linked.before" <(hr_linked_immutable_source)
    hr_repeat_case_snapshot "$ref" > "$w/paged-first-history.before"
    stop_packaged_apps
    kill "$redis_pid";wait "$redis_pid" || true;redis_pid=
    [[ ! -e "$w/dump.rdb" && ! -e "$w/appendonlydir" ]]
    restart_sale_mysql;start_sale_redis cold
    app_stage=-hr-linked-cold
    hr_launch_all_linked_cold
    hr_read_linked_cold cold
    hr_paged_exact_case "$ref" "$version" "$w/hr-full-data" 103 105 403 2
    diff -q "$w/paged-first-history.before" <(hr_repeat_case_snapshot "$ref")
    diff -q "$w/linked.before" <(hr_linked_immutable_source)
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_draft_image_share')" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_draft_image_publication p JOIN marketing_hr_image_origin o ON o.image_uuid=p.image_uuid WHERE o.author_user=103")" == 0 ]]
    verify_repeat_linked_hr "$ref"
    diff -q "$w/paged-first-history.before" <(hr_repeat_case_snapshot "$ref")
    echo HR_PAGED_NATIVE_ORIGINAL_TWO_CASES_AND_ALL_COLD_RECEIPTS_OK
}

hr_repeat_case_snapshot() {
    local old=$1
    sale_mysql_root bk_marketing -e "
        SELECT case_ref,body_digest,reason_digest,company_id,kind,outgoing_user_id,proposed_receiver_user_id,case_state,registered_ms
          FROM marketing_hr_handoff_request WHERE case_ref='$old';
        SELECT version_no,original_store_id,manifest_digest,SHA2(manifest,256),phase
          FROM marketing_hr_case_version WHERE case_ref='$old' ORDER BY version_no;
        SELECT version_no,action_name,actor_id,request_id,action_digest,SHA2(auth_wire,256)
          FROM marketing_hr_case_user_action WHERE case_ref='$old' ORDER BY version_no,action_name;
        SELECT version_no,domain_name,effect_name,receipt_id FROM marketing_hr_case_domain_receipt
          WHERE case_ref='$old' ORDER BY version_no,domain_name,effect_name;"
    if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" == 1 ]]; then
        local db table order
        # 不输出原命令/签名正文；全列固定顺序哈希，旧真页及原审批观察不能被后续接手或冷重建覆盖。
        for table in marketing_hr_case_review_pending marketing_hr_case_batch_progress marketing_hr_case_final_progress marketing_hr_case_committed_progress; do
            case "$table" in
                marketing_hr_case_review_pending) order=version_no ;;
                marketing_hr_case_batch_progress) order=version_no,domain_name,effect_name,page_sequence ;;
                *) order=version_no,domain_name,page_sequence ;;
            esac
            printf '%s ' "$table"
            sale_mysql_root bk_marketing -e "SELECT * FROM $table WHERE case_ref='$old' ORDER BY $order" | sha256sum
        done
        for db in customer listing marketing agent; do
            for table in hr_final_prepare_scope hr_final_prepare_page hr_committed_scope hr_committed_page hr_committed_member; do
                case "$table" in *scope) order=version_no;; hr_committed_member) order=version_no,item_ref;; *) order=version_no,family_no,page_offset;; esac
                printf '%s.%s ' "$db" "$table"
                sale_mysql_root "bk_$db" -e "SELECT * FROM $table WHERE case_ref='$old' ORDER BY $order" | sha256sum
            done
        done
    fi
}
hr_capacity111_assert_case(){
    local ref=$1 version=$2 prior=$3 actor=$4 broker=$5 relation_version=$6
    [[ "$ref" =~ ^[0-9a-f-]{36}$ && "$version:$prior:$actor:$broker:$relation_version" =~ ^[0-9]+:[0-9]+:[0-9]+:[0-9]+:[0-9]+$ ]]
    sale_mysql_root bk_customer -e "SELECT resource_kind,resource_id,original_owner,next_owner,next_broker FROM customer_hr_case_fence WHERE case_ref='$ref' AND version_no=$version ORDER BY resource_kind,resource_id" > "$w/role111-capacity-fences.tsv"
    sale_mysql_root bk_customer -e "SELECT p.id,p.owner_user_id,p.broker_id,r.owner_user_id,r.broker_id,r.role_version,r.created_by_user_id,o.store_org_id,o.initial_owner_user_id,o.initial_broker_id FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id JOIN customer_profile_original_store o ON o.profile_id=p.id JOIN customer_hr_case_fence f ON f.resource_kind='PROFILE' AND f.resource_id=p.id AND f.case_ref='$ref' AND f.version_no=$version ORDER BY p.id" > "$w/role111-capacity-profiles.tsv"
    sale_mysql_root bk_customer -e "SELECT d.first_inquiry_id,d.first_source_profile_id,d.first_actor,d.first_broker,d.first_store,c.current_actor,c.current_broker,c.relation_version FROM customer_buyer_project_relationship d JOIN customer_buyer_project_current c ON c.first_inquiry_id=d.first_inquiry_id JOIN customer_hr_case_fence f ON f.resource_kind='PROJECT' AND f.resource_id=d.first_inquiry_id AND f.case_ref='$ref' AND f.version_no=$version ORDER BY d.first_inquiry_id" > "$w/role111-capacity-projects.tsv"
    python3 - "$w" "$prior" "$actor" "$broker" "$relation_version" <<'PY_CAPACITY111'
import json,sys
from pathlib import Path
w=Path(sys.argv[1]);prior,actor,broker,revision=map(int,sys.argv[2:])
d=json.loads((w/'hr-full-data').read_text());ids=set(d['capacityProfiles']);projects={x['relation']:x['source'] for x in d['capacityProjects']}
assert len(ids) in (260,261) and len(projects)==65 and set(projects.values())<=ids
fences={}
for r in (w/'role111-capacity-fences.tsv').read_text().splitlines():
    kind,rid,old,new,b=r.split('\t');key=(kind,int(rid));assert key not in fences;fences[key]=tuple(map(int,(old,new,b)))
for kind,values in (('PROFILE',ids),('INQUIRY',projects),('PROJECT',projects)):
    for rid in values:assert fences.get((kind,rid))==(prior,actor,broker)
profiles={}
for r in (w/'role111-capacity-profiles.tsv').read_text().splitlines():
    rid,*v=map(int,r.split('\t'));assert rid not in profiles;profiles[rid]=v
for rid in ids:assert profiles.get(rid)==[actor,broker,actor,broker,revision,103,881,103,401]
relations={}
for r in (w/'role111-capacity-projects.tsv').read_text().splitlines():
    rid,*v=map(int,r.split('\t'));assert rid not in relations;relations[rid]=v
for rid,source in projects.items():assert relations.get(rid)==[source,103,401,881,actor,broker,revision]
print('CUSTOMER_ROLE111_NATIVE_CAPACITY_PHYSICAL_ALL_ORIGINAL_PROFILES_INQUIRIES_PROJECTS_FENCES_EXACT_OK')
PY_CAPACITY111
}

hr_repeat_second_heads() {
    local first=$1 second=$2 version=$3
    if [[ "$hr_role111_capacity" == 1 ]]; then hr_capacity111_assert_case "$second" "$version" 105 236 436 3; fi
    # 逐域对账独立案的接手关系，不把只读老回执误当成现经办。
    local late_profile_count=0
    if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" == 1 ]]; then late_profile_count=1; fi
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_hr_case_fence
        WHERE case_ref='$second' AND version_no=$version AND original_owner=105 AND next_owner=236 AND next_broker=436")" == "$((6+2*${sales22_waitlist_probe:-0}+1+6*${customer_role110_hr_probe:-0}+390*hr_role111_capacity+late_profile_count+4*hr_role111_coexist*sales22_waitlist_probe))" ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*),COUNT(DISTINCT member_kind) FROM listing_hr_successor_handler
        WHERE case_ref='$second' AND version_no=$version AND previous_actor=105 AND next_actor=236 AND next_broker=436
          AND original_actor=103 AND original_store=881 AND effect_id IS NOT NULL" | tr '	' ':')" == 3:3 ]]
    local expected_marketing_heads=2:2
    if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" == 1 ]]; then expected_marketing_heads=67:3; fi
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*),COUNT(DISTINCT t.resource_kind)
        FROM marketing_hr_successor_transition t JOIN marketing_hr_successor_head h ON h.resource_kind=t.resource_kind
          AND h.resource_id=t.resource_id AND h.case_ref=t.case_ref AND h.case_version=t.case_version AND h.generation=t.generation
        WHERE t.case_ref='$second' AND t.case_version=$version AND t.prev_case_ref='$first' AND t.original_store=881
          AND t.original_actor=103 AND t.outgoing_user=105 AND t.receiver_user=236 AND t.receiver_broker=436
          AND t.generation=2 AND t.member_effect IS NOT NULL" | tr '	' ':')" == "$expected_marketing_heads" ]]
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(DISTINCT i.case_ref),COUNT(h.case_ref) FROM agent_hr_business_domain_items i
        LEFT JOIN agent_hr_current_member h ON h.case_ref=i.case_ref AND h.version_no=i.version_no
           AND h.original_run=i.original_run AND h.family=i.family AND h.case_ref='$second' AND h.version_no=$version
        WHERE i.case_ref IN ('$first','$second') AND i.family='AGENT_RECOVERY_AND_OTHER_WORK'
          AND i.original_run='hr-linked-store-draft' AND i.original_request='hr-linked-save-one'" | tr '	' ':')" == 2:1 ]]
}
hr_launch_linked_cold_app(){
    local name=$1
    if [[ "$name" == customer && "${hr_repeat_probe:-0}" == 1 ]]; then
        launch_packaged_app "$name" --handoff.hr-rehearsal.customer-visibility-transport-probe=true
    elif [[ "$name" == customer && ( "${hr_shared_root_probe:-0}" == 1 || -f "$w/customer-role111-native" ) ]]; then
        # 只留本机合成请求的方法、路径、状态；不记录认证头、查询或正文。
        launch_packaged_app "$name" --handoff.hr-rehearsal.customer-cold-visibility-diagnostic=true \
            --server.tomcat.accesslog.enabled=true "--server.tomcat.accesslog.directory=$logs" \
            --server.tomcat.accesslog.prefix=customer-hr-cold-business-access --server.tomcat.accesslog.file-date-format= \
            "--server.tomcat.accesslog.pattern=%m %U %s" --server.tomcat.accesslog.buffered=false
    else
        launch_packaged_app "$name"
    fi
    wait_frontend_mq_app_rpc "$name"
}
hr_wait_repeat_customer_transport(){
    local service_log="$logs/customer$app_stage.log" held_pid="${app_pids[customer]}"
    local until=$((SECONDS+35))
    while ! grep -Eq 'HR_ISOLATED_CUSTOMER_VISIBILITY_TRANSPORT_READY elapsed_ms=[0-9]+$' "$service_log"; do
        if (( SECONDS>=until )) || ! kill -0 "$held_pid" 2>/dev/null; then
            printf '%s\n' '隔离 Customer 原生可见性回声未就绪，不开始业务验收' >&2
            return 1
        fi
        sleep .25
    done
    kill -0 "$held_pid" 2>/dev/null
}
hr_launch_all_linked_cold(){
    local a
    local order=(auth customer listing marketing memory agent gateway)
    if [[ "${hr_repeat_probe:-0}" == 1 ]]; then
        # 只针对双案原生验收让真实提供者先启动，再由 Customer 同一代理完成传输回声。
        order=(auth listing marketing customer memory agent gateway)
        if [[ "${sales22_waitlist_probe:-0}" == 1 ]]; then order=(auth listing marketing customer memory agent notification gateway); fi
    fi
    for a in "${order[@]}"; do
        hr_launch_linked_cold_app "$a"
        if [[ "$a" == customer && "${hr_repeat_probe:-0}" == 1 ]]; then hr_wait_repeat_customer_transport; fi
    done
}
hr_read_linked_cold(){
    local phase=$1 status
    if BK_HR_SHARED_COLD_LOG="$logs/marketing$app_stage.log" \
        BK_HR_SHARED_CUSTOMER_COLD_LOG="$logs/customer$app_stage.log" \
        BK_HR_SHARED_CUSTOMER_COLD_ACCESS="$logs/customer-hr-cold-business-access.log" \
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" "$phase"; then
        return 0
    else
        status=$?
        # 仍按原失败退出；只让已经在途的只读 RPC 写完诊断，避免清理 MySQL 掩盖首个故障。
        if [[ "${hr_repeat_probe:-0}" == 1 ]]; then sleep 2; fi
        return "$status"
    fi
}
hr_repeat_second_approval_state(){
    local ref="$1" version="$2" digest="$3" accept="$4" approve="$5"
    local uuid='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    [[ "$ref" =~ $uuid && "$version" =~ ^[1-9][0-9]{0,17}$ && "$digest" =~ ^[0-9a-f]{64}$ &&
       "$accept" =~ $uuid && "$approve" =~ $uuid && "$accept" != "$approve" ]] || return 1
    sale_mysql_root bk_marketing -e "
        SET SESSION MAX_EXECUTION_TIME=1500;
        SELECT CONCAT_WS(':',v.phase,
           (SELECT COUNT(*) FROM marketing_hr_case_user_action a WHERE a.case_ref=v.case_ref AND a.version_no=v.version_no
                AND a.action_name='RECIPIENT_ACCEPT' AND a.actor_id=236 AND a.request_id='$accept' AND a.auth_wire IS NOT NULL),
           (SELECT COUNT(*) FROM marketing_hr_case_user_action a WHERE a.case_ref=v.case_ref AND a.version_no=v.version_no
                AND a.action_name='INDEPENDENT_REVIEW' AND a.actor_id=213 AND a.request_id='$approve' AND a.auth_wire IS NOT NULL),
           (SELECT COUNT(*) FROM marketing_hr_case_user_action a WHERE a.case_ref=v.case_ref AND a.version_no=v.version_no
                AND a.action_name='ACTIVATE' AND a.actor_id=213 AND a.auth_wire IS NOT NULL),
           (SELECT COUNT(*) FROM marketing_hr_case_user_action a WHERE a.case_ref=v.case_ref AND a.version_no=v.version_no),
           (SELECT COUNT(*) FROM marketing_hr_case_domain_receipt r WHERE r.case_ref=v.case_ref AND r.version_no=v.version_no AND r.effect_name='PREPARED_NO_EFFECT'),
           (SELECT COUNT(*) FROM marketing_hr_case_domain_receipt r WHERE r.case_ref=v.case_ref AND r.version_no=v.version_no AND r.effect_name='EFFECTIVE'),
           (SELECT COUNT(DISTINCT r.receipt_id) FROM marketing_hr_case_domain_receipt r WHERE r.case_ref=v.case_ref AND r.version_no=v.version_no))
         FROM marketing_hr_case_version v JOIN marketing_hr_handoff_request h ON h.case_ref=v.case_ref
         WHERE v.case_ref='$ref' AND v.version_no=$version AND v.manifest_digest='$digest' AND v.original_store_id=881
           AND h.company_id=50 AND h.outgoing_user_id=105 AND h.proposed_receiver_user_id=236
           AND v.version_no=(SELECT MAX(k.version_no) FROM marketing_hr_case_version k WHERE k.case_ref=v.case_ref);"
}
hr_trace_repeat_second_approval(){
    local observe="$1" ref version digest accept approve extra observed prior= until=$((SECONDS+15))
    read -r ref version digest accept approve extra < "$w/hr-successor-approval-sent" || return 1
    [[ -z "$extra" && "$ref" == "$(cat "$w/hr-full-successor-case-ref")" ]] || return 1
    while :; do
        observed=$(hr_repeat_second_approval_state "$ref" "$version" "$digest" "$accept" "$approve") || return 1
        if [[ "$observed" != "$prior" ]]; then
            if [[ "$observed" =~ ^(ACCEPTED|APPROVED|APPLYING|COMPLETE|REJECTED|STALE):[0-9]:[0-9]:[0-9]:[0-9]:[0-9]:[0-9]:[0-9]$ ]]; then
                printf 'HR_REPEAT_SECOND_APPROVAL_PHYSICAL phase_and_receipt_counts=%s\n' "$observed"
            else
                printf '%s\n' 'HR_REPEAT_SECOND_APPROVAL_PHYSICAL no_exact_case_evidence' >&2
                return 1
            fi
            prior="$observed"
        fi
        [[ "$observed" != 'COMPLETE:1:1:1:3:4:4:8' ]] || return 0
        [[ "$observe" == 1 ]] || return 1
        # 同案原批准只能向前闭合。无权、错键、终止或结构不符不是可等待状态。
        case "$observed" in
            ACCEPTED:1:0:0:1:0:0:0|APPROVED:1:1:0:2:[0-4]:0:[0-4]|APPLYING:1:1:1:3:4:[0-3]:[4-7]) ;;
            *) return 1 ;;
        esac
        (( SECONDS < until )) || return 1
        sleep .25
    done
}
role110_hr_immutable(){
    # 全部首位/原咨询归属证据及独立转交旧回执逐列比较，只允许原当前责任行及原案新回执变化。
    sale_mysql_root bk_customer -e "SELECT * FROM customer_buyer_project_relationship ORDER BY first_inquiry_id;
        SELECT * FROM customer_buyer_project_inquiry ORDER BY inquiry_id;
        SELECT * FROM customer_buyer_project_transfer ORDER BY operator_user_id,request_id" | sha256sum | cut -d' ' -f1
}
verify_repeat_linked_hr() {
    local first=$1 a second version result
    if [[ "${customer_role11_probe:-0}" == 1 ]]; then
        customer_role11_assert_physical 105 403 2 first-cold
    fi
    if [[ "${customer_role17_hr_probe:-0}" == 1 ]]; then customer_role17_hr_assert first-cold "$first"; fi
    hr_repeat_case_snapshot "$first" > "$w/hr-repeat-first-history.before"
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" successor-seed
    if [[ "${customer_role110_hr_probe:-0}" == 1 ]]; then role110_hr_immutable > "$w/role110-hr-all-first-and-audit.before"; fi
    hr_linked_immutable_source > "$w/hr-repeat-original-sources.before"
    hr_full_jvm trigger-successor
    if BK_HR_REPEAT_MARKETING_AUTH_LOG="$logs/marketing$app_stage.log" \
        BK_HR_SHARED_CUSTOMER_COLD_LOG="$logs/customer$app_stage.log" \
        BK_HR_SHARED_CUSTOMER_COLD_ACCESS="$logs/customer-hr-cold-business-access.log" \
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" successor-warm; then
        hr_trace_repeat_second_approval 0
    else
        result=$?
        if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" == 1 && ( "$result" == 78 || "$result" == 79 ) ]]; then
            local digest accept approve
            read -r second version digest accept approve < "$w/hr-successor-approval-sent"
            hr_paged_wait_case "$second" "$version" "$accept" "$approve"
            python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" successor-observe-approved
        else
            [[ "$result" == 79 ]] || return "$result"
            # 只等待原一次审核的确定落库与四域回执，不重发，也不把审批中当成功。
            hr_trace_repeat_second_approval 1 || return "$result"
            python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" successor-observe-approved
            echo HR_REPEAT_SECOND_APPROVAL_EXACT_ORIGINAL_KEY_AND_EIGHT_RECEIPTS_AFTER_SOCKET_TIMEOUT_OK
        fi
    fi
    second=$(cat "$w/hr-full-successor-case-ref")
    [[ "$second" =~ ^[0-9a-f-]{36}$ && "$second" != "$first" ]]
    version=$(python3 -c 'import json,sys; n=json.load(open(sys.argv[1]))["version"]; assert type(n) is int and n>0; print(n)' "$w/hr-successor-expected")
    [[ "$version" =~ ^[1-9][0-9]{0,17}$ ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_handoff_request WHERE company_id=50 AND
        ((case_ref='$first' AND outgoing_user_id=103 AND proposed_receiver_user_id=105) OR
         (case_ref='$second' AND outgoing_user_id=105 AND proposed_receiver_user_id=236))")" == 2 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT(v.phase,':',COUNT(DISTINCT r.domain_name)) FROM marketing_hr_case_version v
        JOIN marketing_hr_case_domain_receipt r ON r.case_ref=v.case_ref AND r.version_no=v.version_no AND r.effect_name='EFFECTIVE'
        WHERE v.case_ref='$second' AND v.version_no=$version AND v.original_store_id=881 GROUP BY v.phase")" == COMPLETE:4 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(DISTINCT r.receipt_id) FROM marketing_hr_case_domain_receipt r
        WHERE r.effect_name='EFFECTIVE' AND r.case_ref IN ('$first','$second')")" == 8 ]]
    hr_repeat_second_heads "$first" "$second" "$version"
    if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" == 1 ]]; then
        hr_paged_exact_case "$second" "$version" "$w/hr-successor-expected" 105 236 436 3
    fi
    hr_repeat_case_snapshot "$second" > "$w/hr-repeat-second-history.before"
    diff -q "$w/hr-repeat-first-history.before" <(hr_repeat_case_snapshot "$first")
    diff -q "$w/hr-repeat-original-sources.before" <(hr_linked_immutable_source)
    if [[ "${customer_role17_hr_probe:-0}" == 1 ]]; then customer_role17_hr_assert second-warm "$first" "$second"; fi
    if [[ "${customer_role110_hr_probe:-0}" == 1 ]]; then
        diff -q "$w/role110-hr-all-first-and-audit.before" <(role110_hr_immutable)
        echo CUSTOMER_ROLE110_NATIVE_PHYSICAL_EVERY_FIRST_ORIGINAL_ATTRIBUTION_AND_PRIOR_TRANSFER_AUDIT_UNCHANGED_OK
    fi
    echo HR_ORDINARY_SECOND_CASE_TWO_DISTINCT_FOUR_DOMAIN_RECEIPTS_OLD_CASE_UNCHANGED_OK
    if [[ "${customer_role11_probe:-0}" == 1 ]]; then
        customer_role11_assert_physical 236 436 3 second-warm
    fi
    stop_packaged_apps
    kill "$redis_pid"
    wait "$redis_pid" || true
    redis_pid=
    [[ ! -e "$w/dump.rdb" && ! -e "$w/appendonlydir" ]]
    local logs="$logs/hr-successor-cold"
    mkdir -m 700 "$logs"
    restart_sale_mysql
    start_sale_redis cold
    app_stage=-hr-successor-cold
    hr_launch_all_linked_cold
    if [[ "$hr_v2_publication_probe" == 0 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt')" == 0 ]]
    else
        hr_v2_assert_original_queue
    fi
    hr_read_linked_cold successor-cold
    if [[ "${customer_role11_probe:-0}" == 1 ]]; then
        customer_role11_assert_physical 236 436 3 second-cold
    fi
    hr_repeat_second_heads "$first" "$second" "$version"
    if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" == 1 ]]; then
        hr_paged_exact_case "$second" "$version" "$w/hr-successor-expected" 105 236 436 3
    fi
    if [[ "${customer_role17_hr_probe:-0}" == 1 ]]; then customer_role17_hr_assert second-cold "$first" "$second"; fi
    if [[ "${customer_role110_hr_probe:-0}" == 1 ]]; then
        diff -q "$w/role110-hr-all-first-and-audit.before" <(role110_hr_immutable)
        echo CUSTOMER_ROLE110_NATIVE_PHYSICAL_EVERY_FIRST_ORIGINAL_ATTRIBUTION_AND_PRIOR_TRANSFER_AUDIT_UNCHANGED_OK
    fi
    [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_publication_command')" == 0 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_viewing_appointment_cancellation
        WHERE actor_user_id=236 AND broker_id=436 AND request_id='hr-combined-receiver-cancel'")" == 1 ]]
    diff -q "$w/hr-repeat-first-history.before" <(hr_repeat_case_snapshot "$first")
    diff -q "$w/hr-repeat-second-history.before" <(hr_repeat_case_snapshot "$second")
    diff -q "$w/hr-repeat-original-sources.before" <(hr_linked_immutable_source)
    if [[ "$hr_v2_publication_probe" == 0 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT((SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt),':',
            (SELECT COUNT(*) FROM marketing_publication_delivery_attempt),':',(SELECT COUNT(*) FROM marketing_campaign_publish_attempt))")" == 0:0:0 ]]
        echo HR_ORDINARY_SECOND_CASE_NATIVE_REAL_COLD_RECEIPTS_AND_OLD_ALL_SOURCES_UNCHANGED_ZERO_SEND_OK
    else
        hr_v2_assert_two_cases "$first" "$second" "$version"
    fi
    if [[ "${sales22_waitlist_probe:-0}" == 1 ]]; then
        compare_waitlist_hr_exact "$first" "$second"
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" sales22-confirm
        verify_sales22_handoff_confirm_only
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" sales22-finish
        verify_sales22_real_physical
    fi
}


hr_v2_seed_department_targets(){
    local index dept actor target epoch
    sale_mysql_root bk_auth -e "INSERT INTO auth_role(id,role_code,role_name) VALUES(240,'HR_V2_EXACT_OPERATOR_QA','合成确切原部门经办'); INSERT INTO auth_role_permission(role_id,permission_code)
         SELECT 240,permission_code FROM auth_permission WHERE permission_code='marketing.campaign.publish' AND active=1;
         INSERT INTO auth_role_permission(role_id,permission_code)
         SELECT 13,permission_code FROM auth_permission WHERE permission_code='marketing.draft.review.own' AND active=1
         ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code)"
    [[ "$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(permission_code) FROM auth_role_permission WHERE role_id=240")" == marketing.campaign.publish ]]
    : > "$w/hr-v2-department-targets"
    for index in 0 1 2 3 4; do
        dept=$((901+index)); actor=$((240+index))
        target="$(python3 -c 'import uuid;print(uuid.uuid4())')"; [[ "$target" =~ ^[0-9a-f-]{36}$ ]]
        sale_mysql_root bk_auth -e "INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES($dept,'HR_V2_QA_$index','合成原部门','DEPARTMENT',50);
            INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
              SELECT $actor,'pilot-hr-v2-operator-$index',password_hash,'合成确切原部门经办','HR_V2_EXACT_OPERATOR_QA',tenant_code,0 FROM user_account WHERE id=103;
            INSERT INTO auth_user_authorization_state(user_id,status) VALUES($actor,'ACTIVE');
            INSERT INTO auth_user_role(user_id,role_id) VALUES($actor,240);
            INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES($actor,$dept,1)"
        epoch="$(sale_mysql_root bk_auth -e "SELECT credential_epoch FROM auth_user_authorization_state WHERE user_id=$actor")"
        [[ "$epoch" =~ ^[1-9][0-9]*$ ]]
        sale_mysql_root bk_marketing -e "INSERT INTO marketing_independent_text_department_target VALUES('$target',50,$dept,1,1);
            INSERT INTO marketing_independent_text_department_grant VALUES('$target',$actor,1,1,$epoch,1)"
        printf '%s %s %s\n' "$dept" "$actor" "$target" >> "$w/hr-v2-department-targets"
    done
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_hr_v2_publication_handler')" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_application')" == 0 ]]
}

hr_v2_original_rows(){
    sale_mysql_root bk_marketing -e "
       SELECT a.application_id,a.company_id,a.applicant_user_id,a.state,a.contract_version,a.checked_at_ms,
              HEX(a.request_key),HEX(a.request_fingerprint),SHA2(a.outcome_json,256),o.original_store,o.original_broker,o.application_task_id,
              o.accepted_sha256,t.owner_user_id,t.run_id,t.stage,SHA2(t.initial_request_json,256)
        FROM marketing_v2_publication_application a
        JOIN marketing_v2_publication_site_origin o ON o.application_id=a.application_id AND o.company_id=a.company_id AND o.author_id=a.applicant_user_id
        JOIN marketing_workflow_draft_task t ON CAST(t.task_id AS BINARY)=CAST(o.application_task_id AS BINARY)
        ORDER BY a.application_id;
       SELECT application_id,message_key,receipt_id,logical_key,sequence_no,predecessor_key,command_id,command_sha256,
              acceptance_sha256,approval_id,company_id,department_id,operator_user_id,applicant_user_id,target_id,target_version,
              claimed_ms,expires_ms,state,finished_ms,broker_topic,broker_name,broker_message_id,broker_queue_id,broker_offset
        FROM marketing_v2_publication_queue_attempt ORDER BY application_id;
       SELECT message_key,material_uuid,material_version,grant_id,expires_ms
        FROM marketing_v2_publication_queue_grant ORDER BY message_key,material_uuid;
       SELECT d.content_id,d.current_revision,d.owner_user_id,v.content_hash,SHA2(v.draft_json,256),
              p.approval_id,p.approved_at,SHA2(p.confirmed_listing_snapshot_json,256)
        FROM marketing_workflow_draft d JOIN marketing_workflow_draft_revision v ON v.content_id=d.content_id AND v.revision_no=d.current_revision
        JOIN marketing_workflow_draft_approval p ON p.content_id=d.content_id AND p.revision_no=d.current_revision WHERE d.owner_user_id=103
        ORDER BY d.content_id,p.approval_id;
       SELECT COUNT(*) FROM marketing_publication_workflow; SELECT COUNT(*) FROM marketing_publication_delivery_attempt;
       SELECT COUNT(*) FROM marketing_campaign_publish_attempt;
       SELECT COUNT(*) FROM marketing_v2_publication_site_display; SELECT COUNT(*) FROM marketing_v2_publication_queued_grant_loss;"
    # RECOVER 历史读不得续租、改原运行态或新写任何命令/交换。
    sale_mysql_root bk_agent -e "
       SELECT actor_id,session_id,SHA2(state_json,256),active_request_id,approval_id,approval_expires_ms,lease_token,lease_until_ms,updated_ms
        FROM agent_supervised_draft_workflow WHERE run_id='hr-linked-store-draft' ORDER BY run_id;
       SELECT request_id,input_hash,required_operation,SHA2(result_json,256)
        FROM agent_supervised_draft_command WHERE run_id='hr-linked-store-draft' ORDER BY request_id;
       SELECT request_id,message_id,sdk_task_id,SHA2(request_json,256),SHA2(result_json,256),observed_ms
        FROM agent_supervised_draft_exchange WHERE run_id='hr-linked-store-draft' ORDER BY request_id,message_id;"
}

hr_v2_read_broker(){
    local label=$1 out="$logs/hr-v2-broker-$1.log"
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --application-v2-handoff \
        "$w/hr-v2-original-queue.json" > "$out" 2>&1
    grep -Fx HR_V2_PUBLICATION_NATIVE_TWO_PHYSICAL_ORIGINAL_BROKER_MESSAGES_NO_DUPLICATE_OK "$out"
    grep '^MQ_COLD_SNAPSHOT ' "$out" > "$w/hr-v2-broker-$label.tsv"
    [[ "$(wc -l < "$w/hr-v2-broker-$label.tsv")" == 2 ]]
}

hr_v2_establish_queue_facts(){
    local app_not_sent app_claimed old_broker until broker_addr
    [[ "$case_mq" == true && "$namesrv" =~ ^127[.]0[.]0[.]1:[0-9]+$ && "$broker" =~ ^[0-9]+$ ]]
    read -r app_not_sent app_claimed < <(python3 -c 'import json,sys,uuid; r=json.load(open(sys.argv[1])); print(*(str(uuid.UUID(r[k]["application"]["applicationId"])) for k in ("notSent","claimed")))' "$w/hr-v2-original-queue.json")
    [[ "$app_not_sent" =~ ^[0-9a-f-]{36}$ && "$app_claimed" =~ ^[0-9a-f-]{36}$ && "$app_not_sent" != "$app_claimed" ]]
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" v2-send-enqueued
    # 原 6.4 已验故障：只丢一次实际 Broker ACK 的 SQL 落账；原物理消息仍存在。
    sale_mysql_root bk_marketing -e "CREATE TRIGGER hr_test_v2_ack_loss BEFORE UPDATE ON marketing_v2_publication_queue_attempt
        FOR EACH ROW SET NEW.state=IF(NEW.application_id='$app_claimed' AND NEW.state='ENQUEUED',NULL,NEW.state)"
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" v2-send-claimed
    sale_mysql_root bk_marketing -e 'DROP TRIGGER hr_test_v2_ack_loss'
    # 原 6.4 已验故障：在真实领取事务结束前期限已到，发送前真 NOT_SENT。
    sale_mysql_root bk_marketing -e "CREATE TRIGGER hr_test_v2_before_transport_expiry BEFORE INSERT ON marketing_v2_publication_queue_attempt
        FOR EACH ROW SET NEW.expires_ms=IF(NEW.application_id='$app_not_sent',NEW.claimed_ms+1+SLEEP(0.05),NEW.expires_ms)"
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" v2-send-notSent
    sale_mysql_root bk_marketing -e 'DROP TRIGGER hr_test_v2_before_transport_expiry'

    # 只停我们当前子进程和独占 Broker。真实生产者在具体原键上遭遇不可用，持久结果只能是 UNKNOWN。
    # 此后使用同一持久 Broker 种子、原端口与原配置重启，不新建主题、不再次发任何原键。
    old_broker="$broker"
    jobs -pr | grep -Fx "$old_broker" >/dev/null
    kill -TERM "$old_broker"
    until=$((SECONDS+45))
    while kill -0 "$old_broker" 2>/dev/null; do [[ "$SECONDS" -lt "$until" ]] || return 1; sleep .1; done
    wait "$old_broker" || true
    broker=''
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" v2-send-unknown
    broker_addr="127.0.0.1:$(sed -n 's/^listenPort=//p' "$w/mq/broker.conf")"
    [[ "$broker_addr" =~ ^127[.]0[.]0[.]1:[0-9]{5}$ ]]
    "${mq_java[@]}" -Xms192m -Xmx512m --add-opens=java.base/java.nio=ALL-UNNAMED \
        --add-exports=java.base/sun.nio.ch=ALL-UNNAMED org.apache.rocketmq.broker.BrokerStartup \
        -c "$w/mq/broker.conf" > "$logs/hr-v2-broker-owned-restart.log" 2>&1 & broker=$!
    wait_case_broker "$broker" "$logs/hr-v2-broker-owned-restart.log" "The broker[packaged-case, $broker_addr] boot success."
    [[ "$(sale_mysql_root bk_marketing -e "SELECT GROUP_CONCAT(state ORDER BY state) FROM marketing_v2_publication_queue_attempt")" == CLAIMED,ENQUEUED,NOT_SENT,OUTCOME_UNKNOWN ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt q
        JOIN marketing_v2_publication_application a ON a.application_id=q.application_id AND a.state='ACCEPTED'
           AND a.contract_version='2.0' AND a.company_id=50 AND a.applicant_user_id=103
           AND CAST(SHA2(a.outcome_json,256) AS BINARY)=CAST(q.acceptance_sha256 AS BINARY)
        WHERE q.expires_ms>q.claimed_ms AND q.sequence_no=1 AND q.predecessor_key IS NULL AND q.target_version=1
           AND q.operator_user_id=q.department_id-661")" == 4 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT(COUNT(*),':',SUM(a.state='ACCEPTED' AND a.contract_version='2.0' AND o.original_store=881
          AND o.original_broker=401 AND o.author_id=103 AND o.company_id=50 AND CAST(o.accepted_sha256 AS BINARY)=CAST(SHA2(a.outcome_json,256) AS BINARY)
          AND t.owner_user_id=103 AND t.run_id='hr-linked-store-draft' AND t.stage='DONE')) FROM marketing_v2_publication_application a
         JOIN marketing_v2_publication_site_origin o ON o.application_id=a.application_id
         JOIN marketing_workflow_draft_task t ON CAST(t.task_id AS BINARY)=CAST(o.application_task_id AS BINARY)")" == 5:5 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT CONCAT((SELECT COUNT(*) FROM marketing_v2_publication_site_display),":",(SELECT COUNT(*) FROM marketing_v2_publication_queued_grant_loss),":",(SELECT COUNT(*) FROM marketing_publication_delivery_attempt),":",(SELECT COUNT(*) FROM marketing_campaign_publish_attempt))')" == 0:0:0:0 ]]
    sale_mysql_root bk_marketing -e "SELECT message_key,expires_ms FROM marketing_v2_publication_queue_attempt ORDER BY message_key" > "$w/hr-v2-queue-deadlines"
    hr_v2_original_rows > "$w/hr-v2-original.before"
    hr_v2_read_broker before
    echo HR_V2_PUBLICATION_NATIVE_REAL_ACCEPTED_ACK_CLAIMED_NOT_SENT_UNKNOWN_ORIGINAL_PHYSICAL_OK
}
hr_v2_assert_original_queue(){
    diff -q "$w/hr-v2-original.before" <(hr_v2_original_rows)
}

hr_v2_assert_two_cases(){
    local first=$1 second=$2 version=$3
    [[ "$(sale_mysql_root bk_marketing -e "
        SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT h.application_id),':',COUNT(DISTINCT h.case_ref),':',COUNT(DISTINCT h.member_effect))
         FROM marketing_hr_v2_publication_handler h
         JOIN marketing_hr_bundle_member m ON m.case_ref=h.case_ref AND m.version_no=h.case_version AND m.member_kind='V2_PUBLICATION'
           AND CAST(m.member_id AS BINARY)=CAST(h.application_id AS BINARY) AND m.member_effect=h.member_effect AND m.member_prepare=h.member_prepare
         JOIN marketing_hr_bundle_claim b ON b.case_ref=h.case_ref AND b.version_no=h.case_version AND b.target_digest=h.target_digest
         JOIN marketing_hr_case_domain_receipt e ON e.case_ref=h.case_ref AND e.version_no=h.case_version AND e.domain_name='MARKETING'
           AND e.effect_name='EFFECTIVE' AND e.receipt_id=b.domain_effect
         JOIN marketing_v2_publication_application a ON a.application_id=h.application_id AND a.applicant_user_id=h.author_id AND a.state='ACCEPTED'
         LEFT JOIN marketing_v2_publication_queue_attempt q ON q.application_id=a.application_id
         WHERE h.company_id=50 AND h.original_store=881 AND h.author_id=103 AND (q.state IS NULL OR q.state IN ('CLAIMED','NOT_SENT','OUTCOME_UNKNOWN'))
           AND ((h.case_ref='$first' AND h.generation=1 AND h.outgoing_id=103 AND h.receiver_id=105 AND h.receiver_broker=403 AND h.predecessor=h.origin_digest)
             OR (h.case_ref='$second' AND h.case_version=$version AND h.generation=2 AND h.outgoing_id=105 AND h.receiver_id=236 AND h.receiver_broker=436
                AND EXISTS (SELECT 1 FROM marketing_hr_v2_publication_handler old WHERE old.application_id=h.application_id
                  AND old.case_ref='$first' AND old.member_effect=h.predecessor AND old.origin_digest=h.origin_digest)))")" == 8:4:2:8 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_hr_v2_publication_handler')" == 8 ]]
    hr_v2_assert_original_queue
    hr_v2_read_broker after
    diff -q "$w/hr-v2-broker-before.tsv" "$w/hr-v2-broker-after.tsv"
    echo HR_V2_PUBLICATION_NATIVE_TWO_DISTINCT_FOUR_DOMAIN_CASES_ORIGINAL_RECEIPTS_DEADLINES_AND_BROKER_BYTES_UNCHANGED_OK
}

verify_packaged_formal_linked_hr(){
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" seed
    if [[ "${customer_role17_hr_probe:-0}" == 1 ]]; then customer_role17_hr_assert initial; fi
    if [[ "${customer_role11_probe:-0}" == 1 ]]; then
        customer_role11_assert_physical 103 401 1 initial-real-create
    fi
    if [[ "$hr_v2_publication_probe" == 1 ]]; then hr_v2_establish_queue_facts; fi
    local save_count="$((1+${hr_multimember_probe:-0}))" home_count="$((1+${hr_multi_listings_probe:-0}))"
    local completed_count="${hr_completed_trade_probe:-0}"
    local trade_draft_count="$((completed_count+2*${hr_internal_case_mq_probe:-0}))"
    local site_count="${hr_site_display_probe:-0}"
    [[ "$(grep -c '^HR_LINKED_REAL_MARKETING_SAVE_RESPONSE_DROPPED_ONCE$' "$logs/agent.log")" == "$save_count" ]]
    if [[ "$hr_combined_probe" == 1 ]]; then
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 1 ]]
        if [[ "${hr_multimember_probe:-0}" == 1 ]]; then
            # 第三方原生根图是同店独立上游，不能计入原经办人交接清单。
            [[ "$(sale_mysql_root bk_listing -e "SELECT GROUP_CONCAT(CONCAT(actor_user_id,':',n) ORDER BY actor_user_id SEPARATOR ',') FROM (SELECT actor_user_id,COUNT(*) AS n FROM listing_registration_day_store_origin WHERE company_id=50 AND current_store_org_id=881 AND verified_at_epoch>0 GROUP BY actor_user_id) g")" == "103:$((4+home_count+completed_count)),105:1,216:1" ]]
            [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_registration_day_store_origin')" == "$((6+home_count+completed_count+site_count))" ]]
            if [[ "$site_count" == 1 ]]; then
                [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_registration_day_store_origin WHERE company_id=50 AND actor_user_id=214 AND current_store_org_id=882 AND verified_at_epoch>0")" == 1 ]]
            fi
        else
            [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_registration_day_store_origin')" == "$((3+hr_station_rights_probe+${sales22_waitlist_probe:-0}))" ]]
        fi
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_draft_day_store_origin')" == "$((1+hr_station_rights_probe-hr_dual_pending_probe+3*${hr_multimember_probe:-0}+completed_count+2*${sales22_waitlist_probe:-0}))" ]]
        if [[ "${sales22_waitlist_probe:-0}" == 1 ]]; then
            sales22_waitlist_snapshot > "$w/sales22-original-order.before"
            [[ "$(wc -l < "$w/sales22-original-order.before")" == 4 ]]
            if [[ "$hr_role111_coexist" == 1 ]]; then sales22_waitlist_snapshot immutable > "$w/sales22-original-immutable.before"; fi
        fi
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_single_submission_day_store_origin')" == "$((1+hr_station_rights_probe-hr_dual_pending_probe+3*${hr_multimember_probe:-0}+completed_count+${sales22_waitlist_probe:-0}))" ]]
        if [[ "${hr_dual_pending_probe:-0}" == 1 ]]; then
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_collab_registration_day_store_origin o JOIN listing_signing_collaboration c ON c.collaboration_id=o.collaboration_id JOIN listing_signing_registration r ON r.signing_id=o.signing_id JOIN listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.hold_id=o.hold_id WHERE r.registration_revision=1 AND r.status='PENDING_REVIEW' AND r.registered_ms<c.expires_ms AND c.seller_user_id=103 AND c.buyer_user_id=214 AND o.current_store_org_id=881")" == 1 ]]
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_collaboration_side WHERE (side_name='seller' AND actor_user_id=103 AND original_store=881) OR (side_name='buyer' AND actor_user_id=214 AND original_store=882)")" == 2 ]]
            [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_hr_collaboration_registration_buyer')" == 0 ]]
        fi
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_first_day_store_origin')" == "$((save_count+completed_count))" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_return')" == "$save_count" ]]
        local initial_private_import_count
        initial_private_import_count="$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_private_import_origin WHERE original_author_id=103 AND original_store_id=881")"
        [[ "$initial_private_import_count" == "$((1+${hr_multimember_probe:-0}+30*hr_role111_capacity*$(test -f "$w/customer-role111-native" && echo 1 || echo 0)))" ]] || {
            printf 'HR_FORMAL_NATIVE_INITIAL_PRIVATE_IMPORT_COUNT_MISMATCH actual=%s\n' "$initial_private_import_count" >&2
            return 1
        }
        printf 'HR_FORMAL_NATIVE_INITIAL_PRIVATE_IMPORT_COUNT_OK actual=%s\n' "$initial_private_import_count"
    else
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 0 ]]
    fi
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_user_role u JOIN auth_role_permission p ON p.role_id=u.role_id WHERE u.user_id=105 AND p.permission_code IN ('listing.viewing.appointment.read.own','listing.viewing.appointment.cancel.own')")" == 2 ]]
    local frozen_image_case=""
    if [[ "${hr_store_first_image_probe:-0}" == 1 ]]; then
        frozen_image_case=" OR (o.revision_no=1 AND d.current_revision=2 AND EXISTS(
            SELECT 1 FROM marketing_hr_workflow_review_origin e WHERE e.save_task_id=o.task_id
              AND e.content_id=o.content_id AND e.revision_no=2 AND e.step_kind='OPEN'))"
    fi
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_workflow_save_origin o JOIN marketing_workflow_draft d ON d.content_id=o.content_id AND (d.current_revision=o.revision_no $frozen_image_case) JOIN marketing_workflow_draft_receipt r ON r.task_id=o.task_id AND r.request_message_id=o.continuation_id WHERE o.author_user_id=103 AND o.store_org_id=881 AND o.company_id=50 AND o.content_hash REGEXP '^[0-9a-f]{64}$' AND r.request_hash=o.continuation_digest")" == "$save_count" ]]
    local first_image_sql=""
    if [[ "${hr_store_first_image_probe:-0}" == 1 ]]; then
        first_image_sql="SELECT e.content_id,e.content_hash,e.original_deadline,a.image_uuid,a.image_version,a.source_hash,a.rendered_hash
            FROM marketing_hr_workflow_review_origin e
            JOIN marketing_hr_workflow_save_origin o ON o.task_id=e.save_task_id AND o.content_id=e.content_id
              AND o.revision_no=1 AND o.author_user_id=e.original_actor AND o.store_org_id=e.original_store
            JOIN marketing_workflow_draft d ON d.content_id=e.content_id AND d.current_revision=e.revision_no
              AND d.active_review_task_id=e.review_task_id AND d.review_expires_at=e.original_deadline
            JOIN marketing_workflow_draft_revision v ON v.content_id=e.content_id AND v.revision_no=e.revision_no
              AND v.content_hash=e.content_hash
            JOIN marketing_workflow_draft_receipt r ON r.task_id=e.review_task_id AND r.request_message_id=e.request_message_id
              AND r.request_hash=e.request_digest
            JOIN marketing_reviewed_image_artifact a ON a.content_id=v.content_id AND a.draft_revision=v.revision_no
              AND CAST(a.rendered_hash AS BINARY)=CAST(SHA2(a.png_bytes,256) AS BINARY)
            WHERE e.original_actor=103 AND e.original_store=881 AND e.company_id=50 AND e.step_kind='OPEN'
              AND e.revision_no=2 ORDER BY e.content_id,a.image_uuid"
        sale_mysql_root bk_marketing -e "$first_image_sql" > "$w/first-image.before"
        [[ "$(wc -l < "$w/first-image.before")" == 1 ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
        echo STUDIO_V2_FIRST_IMAGE_NATIVE_PHYSICAL_EXACT_REVIEW_PNG_ZERO_DELIVERY_OK
    fi
    if [[ "${hr_store_original_review_probe:-0}" == 1 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e "SELECT GROUP_CONCAT(CONCAT(step_kind,':',n) ORDER BY step_kind SEPARATOR ',') FROM (SELECT step_kind,COUNT(*) n FROM marketing_hr_workflow_review_origin WHERE original_actor=103 AND original_store=881 AND company_id=50 GROUP BY step_kind) t")" == APPROVED:1,DECISION:1,OPEN:2 ]]
        [[ "$(sale_mysql_root bk_agent -e "SELECT GROUP_CONCAT(JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.status')) ORDER BY w.run_id SEPARATOR ',') FROM agent_hr_draft_original_scope a JOIN agent_supervised_draft_command c ON c.run_id=a.run_id AND c.request_id=a.request_id JOIN agent_supervised_draft_workflow w ON w.run_id=a.run_id AND w.actor_id=a.actor_id WHERE a.actor_id='103' AND a.original_store=881 AND w.active_request_id IS NULL AND w.lease_token IS NULL AND JSON_UNQUOTE(JSON_EXTRACT(c.result_json,'$.status'))='SAVED'")" == WAITING_HUMAN,APPROVED ]]
        echo HR_FORMAL_EXACT_ORIGINAL_WAITING_AND_APPROVED_SAME_STORE_DURABLE_SOURCES_OK
    elif [[ "$hr_v2_publication_probe" == 1 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e "SELECT GROUP_CONCAT(step_kind ORDER BY step_kind) FROM marketing_hr_workflow_review_origin WHERE original_actor=103 AND original_store=881 AND company_id=50")" == APPROVED,DECISION,OPEN ]]
        [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_supervised_draft_workflow WHERE run_id='hr-linked-store-draft' AND actor_id='103' AND active_request_id IS NULL AND lease_token IS NULL AND JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.status'))='APPROVED'")" == 1 ]]
    else
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_hr_draft_original_scope a JOIN agent_supervised_draft_command c ON c.run_id=a.run_id AND c.request_id=a.request_id JOIN agent_supervised_draft_workflow w ON w.run_id=a.run_id AND w.active_request_id=a.request_id WHERE a.actor_id='103' AND a.original_store=881 AND c.result_json IS NULL AND JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.status'))='RECOVERY_REQUIRED'")" == "$save_count" ]]
    fi
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_hr_scope_admission WHERE kind='SUPERVISED_DRAFT' AND entry_id IN ('hr-linked-store-draft','hr-linked-store-draft-second') AND actor_id=103 AND company_id=50 AND original_store=881 AND ingress_digest REGEXP '^[a-f0-9]{64}$'")" == "$save_count" ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_workflow_draft_save_lineage')" == 0 ]]
    if [[ "$completed_count" == 1 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_trade_draft_store_origin WHERE author_user_id=103 AND company_id=50 AND store_id=881")" == "$trade_draft_count" ]]
        if [[ "${hr_internal_case_mq_probe:-0}" == 1 ]]; then
            sale_mysql_root bk_marketing -e "DROP TRIGGER hr_test_original_case_ack_lost"
            hr_assert_internal_mq
        fi
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_transfer_completion")" == 1 ]]
    fi
    if [[ "${hr_legacy_work_grant_probe:-0}" == 1 ]]; then hr_legacy_work_grant_warm; fi
    [[ -z "${hr_legacy_work_grant_probe:-}" || "$hr_legacy_work_grant_probe" != 1 || -s "$w/workgrant-legacy.before" ]]
    hr_linked_immutable_source > "$w/linked.before"
    local site_loss_cutoff=""
    if [[ "$site_count" == 1 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_site_display')" == 2 ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt')" == 0 ]]
        site_loss_cutoff="$(sale_mysql_root bk_marketing -e 'SELECT cutoff_ms FROM marketing_v2_publication_site_loss WHERE withdrawn_ms IS NULL AND cutoff_ms=loss_ms')"
        [[ "$site_loss_cutoff" =~ ^[0-9]{13}$ ]]
        # 独占测试库的业务登记时钟为北京时间次日，真实网关验签继续使用实际安全时钟。
        # 仅在这次实际 HR 请求 INSERT 的瞬间模拟时间，不修改撤权事实、原期限或历史行。
        local next_day="$((site_loss_cutoff+86400000))"
        sale_mysql_root bk_marketing -e "CREATE TRIGGER hr_test_site_business_registration_clock BEFORE INSERT ON marketing_hr_handoff_request
            FOR EACH ROW SET NEW.registered_ms=IF(NEW.company_id=50 AND NEW.outgoing_user_id=103 AND NEW.proposed_receiver_user_id=105,$next_day,NEW.registered_ms)"
    fi
    hr_full_jvm trigger
    if [[ "$site_count" == 1 ]]; then sale_mysql_root bk_marketing -e 'DROP TRIGGER hr_test_site_business_registration_clock'; fi
    if [[ -f "$w/customer-role111-native" ]]; then
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" role111-frozen
        # 既有全部源不变；容量案另外真实添加一个原档，旧冻结版均无人工或域生效。
        hr_linked_immutable_source > "$w/linked.late"
        [[ -z "$(LC_ALL=C comm -23 <(LC_ALL=C sort "$w/linked.before") <(LC_ALL=C sort "$w/linked.late"))" ]]
        [[ "$(LC_ALL=C comm -13 <(LC_ALL=C sort "$w/linked.before") <(LC_ALL=C sort "$w/linked.late") | wc -l)" == "$((1+hr_role111_capacity))" ]]
        local stale_ref stale_version
        stale_ref="$(cat "$w/hr-full-one-case-ref")"; [[ "$stale_ref" =~ ^[0-9a-f-]{36}$ ]]
        stale_version="$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); assert type(d["staleVersion"]) is int and d["staleVersion"]>0; print(d["staleVersion"])' "$w/hr-full-data")"
        [[ "$(sale_mysql_root bk_marketing -e "SELECT phase FROM marketing_hr_case_version WHERE case_ref='$stale_ref' AND version_no=$stale_version")" == STALE ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_case_user_action WHERE case_ref='$stale_ref'")" == 0 ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE case_ref='$stale_ref'")" == 0 ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_private_import_origin WHERE original_author_id=103 AND original_store_id=881")" == "$((2+30*hr_role111_capacity))" ]]
        mv "$w/linked.late" "$w/linked.before"
        echo CUSTOMER_ROLE111_NATIVE_PHYSICAL_OLD_SOURCE_AND_UNACCEPTED_STALE_VERSION_ZERO_EFFECT_OK
    fi
    if [[ "${BK_CUSTOMER_ROLE111_PAGED_NATIVE:-0}" == 1 ]]; then
        hr_paged_role111_normal
        return
    fi
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" prepare-negative
    local ref version original hash query a
    ref="$(cat "$w/hr-full-one-case-ref")"; [[ "$ref" =~ ^[0-9a-f-]{36}$ ]]
    version="$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); assert type(d["version"]) is int and d["version"]>0; print(d["version"])' "$w/hr-full-data")"
    [[ "$version" =~ ^[1-9][0-9]{0,17}$ ]]
    grep -Fq '隔离 Listing 同案事务未落账 sqlState=45000 errno=33927' "$logs/listing.log"
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_registered_property_handler WHERE case_ref='$ref'")" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE case_ref='$ref' AND version_no=$version AND effect_name='EFFECTIVE'")" == 0 ]]
    diff -q "$w/linked.before" <(hr_linked_immutable_source)
    original="SELECT SHA2(auth_wire,256) FROM marketing_hr_case_user_action WHERE case_ref='$ref' AND version_no=$version AND action_name='INDEPENDENT_REVIEW'"
    hash="$(sale_mysql_root bk_marketing -e "$original")"; [[ "$hash" =~ ^[0-9a-f]{64}$ ]]
    if [[ "$hr_combined_probe" == 1 ]]; then
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_appointment_handler WHERE case_ref='$ref'")" == 0 ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_transfer_handler WHERE case_ref='$ref'")" == 0 ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_mixed_claim WHERE case_ref='$ref' AND domain_effect IS NOT NULL")" == 0 ]]
    fi
    echo HR_LINKED_NATIVE_EXACT_PREPARE_ROLLBACK_STILL_ZERO_EFFECT_OK
    sale_mysql_root bk_listing -e "DROP TRIGGER hr_test_linked_prepare_rollback"
    if [[ "${hr_station_precommit_probe:-0}" == 1 ]]; then
        # 只在一次性原生库使第一次提交点失败，保留真实签收、独审和四个真实准备。
        sale_mysql_root bk_marketing <<'SQL'
DELIMITER //
CREATE TRIGGER hr_test_precommit_abort BEFORE INSERT ON marketing_hr_case_user_action FOR EACH ROW
BEGIN
    IF NEW.action_name='ACTIVATE' THEN
        SIGNAL SQLSTATE '45000' SET MYSQL_ERRNO=33930,MESSAGE_TEXT='isolated precommit activation abort';
    END IF;
END//
DELIMITER ;
SQL
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" activation-rollback
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(DISTINCT domain_name) FROM marketing_hr_case_domain_receipt WHERE case_ref='$ref' AND version_no=$version AND effect_name='PREPARED_NO_EFFECT'")" == 4 ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_mixed_claim WHERE case_ref='$ref' AND version_no=$version AND direct_prepare IS NOT NULL AND domain_effect IS NULL")" == 1 ]]
        sale_mysql_root bk_marketing -e "DROP TRIGGER hr_test_precommit_abort"
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" revoke-before-commit
        local zero_state="SELECT CONCAT(phase,':',(SELECT COUNT(*) FROM marketing_hr_case_user_action a WHERE a.case_ref=v.case_ref AND a.version_no=v.version_no AND a.action_name='ACTIVATE'),':',(SELECT COUNT(*) FROM marketing_hr_case_domain_receipt r WHERE r.case_ref=v.case_ref AND r.version_no=v.version_no AND r.effect_name='EFFECTIVE')) FROM marketing_hr_case_version v WHERE case_ref='$ref' AND version_no=$version"
        [[ "$(sale_mysql_root bk_marketing -e "$zero_state")" == APPROVED:0:0 ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_derivative_root_revocation WHERE revoked_by=215")" == 1 ]]
        [[ "$(sale_mysql_root bk_marketing -e "$original")" == "$hash" ]]
        diff -q "$w/linked.before" <(hr_linked_immutable_source)
        stop_packaged_apps
        kill "$redis_pid"
        wait "$redis_pid" || true
        redis_pid=
        [[ ! -e "$w/dump.rdb" && ! -e "$w/appendonlydir" ]]
        restart_sale_mysql
        start_sale_redis cold
        app_stage=-hr-station-precommit-cold
        for a in auth customer listing marketing memory agent gateway; do launch_packaged_app "$a"; wait_frontend_mq_app_rpc "$a"; done
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" precommit-cold
        [[ "$(sale_mysql_root bk_marketing -e "$zero_state")" == APPROVED:0:0 ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_derivative_root_revocation")" == 1 ]]
        [[ "$(sale_mysql_root bk_marketing -e "$original")" == "$hash" ]]
        diff -q "$w/linked.before" <(hr_linked_immutable_source)
        echo HR_STATION_REAL_UPSTREAM_REVOKE_BEFORE_COMMIT_REPLAY_COLD_ZERO_EFFECT_OK
        return
    fi
    if [[ "$hr_station_rights_probe" == 1 ]]; then
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" committed-negative
        [[ "$(sale_mysql_root bk_marketing -e "SELECT phase FROM marketing_hr_case_version WHERE case_ref='$ref' AND version_no=$version")" == APPLYING ]]
        grep -Fq '隔离营销同案承诺成员未落账 sqlState=45000 errno=33928' "$logs/marketing.log"
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE case_ref='$ref' AND version_no=$version AND effect_name='EFFECTIVE'")" == 2 ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_mixed_claim WHERE case_ref='$ref' AND version_no=$version AND direct_prepare IS NOT NULL AND domain_effect IS NULL")" == 1 ]]
        if [[ "${hr_derivative_manager_probe:-0}" == 1 ]]; then
            # 正例保留真实上游，既有撤回后提交/恢复负例由原分支继续验收。
            [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_derivative_root_revocation')" == 0 ]]
        else
            python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" revoke-while-committed
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_derivative_root_revocation WHERE revoked_by=215")" == 1 ]]
        fi
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_direct_source_decision")" == 0 ]]
        sale_mysql_root bk_marketing -e "DROP TRIGGER hr_test_committed_direct_once"
    fi
    BK_HR_SHARED_CUSTOMER_COLD_LOG="$logs/customer$app_stage.log" \
        BK_HR_SHARED_CUSTOMER_COLD_ACCESS="$logs/customer-hr-cold-business-access.log" \
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" resume
    if [[ "$sales22_waitlist_probe" == 1 && "$hr_role111_coexist" == 1 ]]; then
        diff -q "$w/sales22-original-immutable.before" <(sales22_waitlist_snapshot immutable)
        verify_sales22_handoff_confirm_only
        sales22_waitlist_snapshot > "$w/sales22-B-confirmed.before-second"
    fi
    if [[ "$hr_v2_publication_probe" == 1 ]]; then
        hr_v2_assert_original_queue
        echo HR_V2_PUBLICATION_NATIVE_OLD_SAVE_COMMAND_EXCHANGES_WORKFLOW_AND_QUEUE_PHYSICAL_UNCHANGED_OK
    fi
    [[ "$(sale_mysql_root bk_marketing -e "$original")" == "$hash" ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(DISTINCT domain_name) FROM marketing_hr_case_domain_receipt WHERE case_ref='$ref' AND version_no=$version AND effect_name='EFFECTIVE'")" == 4 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_registered_property_handler WHERE case_ref='$ref' AND version_no=$version AND original_actor=103 AND original_store=881 AND next_actor=105 AND effect_id IS NOT NULL")" == "$home_count" ]]
    if [[ "$home_count" == 2 ]]; then hr_verify_exact_linked_listings "$ref" "$version"; fi
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_workflow_save_handler WHERE case_ref='$ref' AND case_version=$version AND author_user_id=103 AND receiver_user_id=105 AND original_store=881 AND effective_receipt IS NOT NULL")" == "$save_count" ]]
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_hr_business_domain_state s JOIN agent_hr_business_domain_items i ON s.case_ref=i.case_ref AND s.version_no=i.version_no WHERE s.case_ref='$ref' AND s.version_no=$version AND s.receiver_user=105 AND s.effect_receipt IS NOT NULL AND i.family='AGENT_RECOVERY_AND_OTHER_WORK'")" == "$save_count" ]]
    if [[ "$site_count" == 1 ]]; then
        # 比较两个真实持久时刻的北京时间日期，不修改已经发生的原失权。
        local loss_query="SELECT h.original_cutoff_ms,l.loss_ms,h.outgoing_id,h.receiver_id,h.receiver_broker,h.original_store,
             b.member_effect,d.publisher_id,o.author_id,o.accepted_sha256,h.case_ref,h.case_version
            FROM marketing_hr_site_loss_handler h JOIN marketing_v2_publication_site_loss l ON l.loss_id=h.loss_id
            JOIN marketing_v2_publication_site_display d ON d.display_id=l.display_id
            JOIN marketing_v2_publication_site_origin o ON o.application_id=d.application_id
            JOIN marketing_hr_bundle_member b ON b.case_ref=h.case_ref AND b.version_no=h.case_version
                AND b.member_kind='SITE_LOSS' AND b.member_id=h.loss_id AND b.member_effect=h.member_effect
            JOIN marketing_hr_handoff_request r ON r.case_ref=h.case_ref
            WHERE h.case_ref='$ref' AND h.case_version=$version AND h.original_cutoff_ms=$site_loss_cutoff AND h.original_cutoff_ms=l.cutoff_ms
                AND h.outgoing_id=103 AND h.receiver_id=105 AND h.receiver_broker=403 AND h.original_store=881 AND d.publisher_id=228 AND o.author_id=103
                AND ((r.registered_ms+28800000) DIV 86400000)=((l.loss_ms+28800000) DIV 86400000)+1"
        sale_mysql_root bk_marketing -e "$loss_query" > "$w/site-loss.next-day.before"
        [[ "$(wc -l < "$w/site-loss.next-day.before" | tr -d '[:space:]')" == 1 ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_site_loss WHERE withdrawn_ms IS NULL')" == 1 ]]
        echo HR_V2_SITE_NATIVE_CONTROLLED_BEIJING_NEXT_DAY_AUDIT_AND_PERMISSION_OK
        sale_mysql_root bk_marketing -e 'DROP TRIGGER hr_test_site_disposition_unavailable'
        for ((i=0;i<25;i++)); do
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_v2_publication_site_loss WHERE cutoff_ms=$site_loss_cutoff AND withdrawn_ms>=loss_ms")" == 1 ]] && break
            sleep 1
        done
        [[ "$i" -lt 25 ]]
    fi
    query="SELECT domain_name,effect_name,receipt_id FROM marketing_hr_case_domain_receipt WHERE case_ref='$ref' AND version_no=$version ORDER BY domain_name,effect_name"
    sale_mysql_root bk_marketing -e "$query" > "$w/linked.receipts"
    if [[ "$hr_role111_capacity" == 1 ]]; then hr_capacity111_assert_case "$ref" "$version" 103 105 403 2; fi
    if [[ -f "$w/customer-role111-native" ]]; then
        local role111_q="SELECT m.image_uuid,m.author_user_id,m.manager_user_id,m.manager_broker_id,m.original_store,m.private_hash,x.member_effect,d.receipt_id FROM bk_marketing.marketing_hr_private_import_manager m JOIN bk_marketing.marketing_hr_bundle_member x ON x.case_ref=m.case_ref AND x.version_no=m.case_version AND x.member_kind='PRIVATE_PNG' AND x.member_id=m.image_uuid AND x.member_effect=m.domain_receipt JOIN bk_marketing.marketing_hr_bundle_claim b ON b.case_ref=m.case_ref AND b.version_no=m.case_version AND b.target_digest=m.target_digest JOIN bk_marketing.marketing_hr_case_domain_receipt d ON d.case_ref=b.case_ref AND d.version_no=b.version_no AND d.domain_name='MARKETING' AND d.effect_name='EFFECTIVE' AND d.receipt_id=b.domain_effect JOIN bk_marketing.marketing_private_image_import i ON i.image_uuid=m.image_uuid AND i.owner_user_id=m.author_user_id AND i.content_hash=m.private_hash WHERE m.case_ref='$ref' AND m.case_version=$version AND m.author_user_id=103 AND m.manager_user_id=105 AND m.manager_broker_id=403 AND m.original_store=881 AND x.member_effect IS NOT NULL ORDER BY m.image_uuid"
        sale_mysql_root -e "$role111_q" > "$w/role111-private.before"
        [[ "$(wc -l < "$w/role111-private.before")" == "$((2+30*hr_role111_capacity))" ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_draft_image_share')" == 0 ]]
        if [[ "$hr_role111_capacity" == 1 ]]; then
            local role111_generated_q="SELECT m.image_uuid,m.author_user,m.manager_user,m.manager_broker,m.original_store,m.source_version,m.effect_receipt FROM bk_marketing.marketing_hr_direct_source_responsibility m JOIN bk_marketing.marketing_hr_bundle_member x ON x.case_ref=m.case_ref AND x.version_no=m.case_version AND x.member_kind='DIRECT_SOURCE' AND x.member_id=m.image_uuid AND x.member_effect=m.effect_receipt JOIN bk_marketing.marketing_hr_bundle_claim b ON b.case_ref=m.case_ref AND b.version_no=m.case_version JOIN bk_marketing.marketing_hr_case_domain_receipt d ON d.case_ref=b.case_ref AND d.version_no=b.version_no AND d.domain_name='MARKETING' AND d.effect_name='EFFECTIVE' AND d.receipt_id=b.domain_effect WHERE m.case_ref='$ref' AND m.case_version=$version AND m.author_user=103 AND m.manager_user=105 AND m.manager_broker=403 AND m.original_store=881 AND m.source_kind='ORIGINAL_DRAFT' AND m.source_revision=2 AND m.publication_id IS NULL AND m.effect_receipt IS NOT NULL ORDER BY m.image_uuid"
            sale_mysql_root -e "$role111_generated_q" > "$w/role111-generated.before"
            python3 - "$w" <<'PY_ROOT111'
import json,sys
from pathlib import Path
w=Path(sys.argv[1]);d=json.loads((w/'hr-full-data').read_text())
expected={x['imageUuid'] for x in d['capacityRoots']};assert len(expected)==34
rows=[line.split('\t') for line in (w/'role111-generated.before').read_text().splitlines()]
assert len(rows)==34 and {r[0] for r in rows}==expected and all(r[1:5]==['103','105','403','881'] for r in rows)
print('CUSTOMER_ROLE111_NATIVE_CAPACITY_PHYSICAL_GENERATED_34_PRIVATE_ORIGINAL_MEMBERS_AND_RECEIPT_OK')
PY_ROOT111
        fi
    fi
    if [[ "${hr_multimember_probe:-0}" == 1 ]]; then
        local bundle_q="SELECT x.member_kind,x.member_id,x.member_version,x.member_prepare,x.member_effect FROM bk_marketing.marketing_hr_bundle_member x JOIN bk_marketing.marketing_hr_bundle_claim m ON m.case_ref=x.case_ref AND m.version_no=x.version_no JOIN bk_marketing.marketing_hr_case_domain_receipt d ON d.case_ref=m.case_ref AND d.version_no=m.version_no AND d.receipt_id=m.domain_effect AND d.domain_name='MARKETING' AND d.effect_name='EFFECTIVE' WHERE m.case_ref='$ref' AND m.version_no=$version AND x.member_effect IS NOT NULL ORDER BY x.member_kind,x.member_id"
        sale_mysql_root -e "$bundle_q" > "$w/linked.bundle"
        [[ "$(awk '$1=="PRIVATE_PNG"{p++} $1=="DIRECT_SOURCE"{d++} $1=="STORE_DRAFT"{s++} $1=="TRADE_DRAFT"{t++} END{print p ":" d ":" s ":" (t+0)}' "$w/linked.bundle")" == "2:$((4+${hr_internal_case_mq_probe:-0}+${hr_internal_case_group_mq_probe:-0})):2:$trade_draft_count" ]]
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_direct_source_responsibility m JOIN marketing_hr_image_origin o ON o.image_uuid=m.image_uuid AND o.author_user=m.author_user AND o.company_id=m.company_id AND o.original_store=m.original_store WHERE m.case_ref='$ref' AND m.case_version=$version AND m.source_kind IN ('ORIGINAL_DRAFT','DERIVATIVE_DRAFT') AND m.author_user=103 AND m.manager_user=105 AND m.publication_id IS NULL AND m.effect_receipt IS NOT NULL")" == 2 ]]
    fi
    diff -q "$w/linked.before" <(hr_linked_immutable_source)
    local derivative_sql=""
    if [[ "${hr_derivative_manager_probe:-0}" == 1 ]]; then
        local direct old_grant new_grant actual_revocation child_one child_two child_three
        read -r direct old_grant new_grant actual_revocation child_one child_two child_three < <(python3 - "$w/hr-full-data" <<'PY'
import json,sys,uuid
d=json.load(open(sys.argv[1]))
p=d['direct_proof']
ids=[d['direct_source'],d['direct_old_grant'],p['approved']['grant']['grantId'],p['revoked']['revocationRef'],
     *(i['image']['imageUuid'] for i in p['drafts'])]
assert len(ids)==len(set(ids))==7
print(*(str(uuid.UUID(i)) for i in ids))
PY
        )
        derivative_sql="SELECT g.grant_id,d.decision_id,d.decided_by,UNIX_TIMESTAMP(d.decided_at),
           h.case_ref,h.case_version,h.effect_receipt,b.publication_id,b.content_hash,original.creator_id,
           a.source_revision,a.source_hash,a.requester_id,HEX(a.requested_use),pb.parent_grant_id,
           x.revocation_id,x.revoked_by,UNIX_TIMESTAMP(x.revoked_at),
           c.image_uuid,c.creator_id,c.source_revision,c.source_hash,c.content_hash,SHA2(c.png_bytes,256)
          FROM marketing_derivative_root_grant g
          JOIN marketing_derivative_decision d ON d.decision_id=g.decision_id AND d.outcome='APPROVE'
          JOIN marketing_derivative_application a ON a.application_id=d.application_id AND a.requester_id=216
          JOIN marketing_derivative_parent_binding pb ON pb.application_id=a.application_id
          JOIN marketing_root_derivative_publication b ON b.image_uuid=a.source_uuid AND b.publication_id=pb.source_publication_id
          JOIN marketing_root_derivative_draft original ON original.image_uuid=b.image_uuid
          JOIN marketing_hr_direct_source_responsibility h ON BINARY h.image_uuid=BINARY b.image_uuid
             AND BINARY h.publication_id=BINARY b.publication_id AND BINARY h.parent_hash=BINARY b.content_hash
          JOIN marketing_hr_mixed_claim m ON m.case_ref=h.case_ref AND m.version_no=h.case_version AND m.direct_effect=h.effect_receipt
          JOIN marketing_hr_case_domain_receipt e ON e.case_ref=h.case_ref AND e.version_no=h.case_version
             AND e.receipt_id=m.domain_effect AND e.domain_name='MARKETING' AND e.effect_name='EFFECTIVE'
          JOIN marketing_root_derivative_draft c ON c.direct_grant_id=g.grant_id AND c.source_uuid=a.source_uuid
             AND c.source_revision=a.source_revision AND c.source_hash=a.source_hash AND c.creator_id=216
             AND c.content_hash=SHA2(c.png_bytes,256)
          LEFT JOIN marketing_derivative_root_revocation x ON x.grant_id=g.grant_id
          LEFT JOIN marketing_hr_direct_source_decision proof ON proof.decision_id=d.decision_id
             AND proof.image_uuid=h.image_uuid AND proof.publication_id=h.publication_id AND proof.effect_receipt=h.effect_receipt
          WHERE h.case_ref='$ref' AND h.case_version=$version AND h.company_id=50 AND h.original_store=881
             AND h.source_kind='DERIVATIVE' AND h.author_user=103 AND h.manager_user=105 AND original.creator_id=103
             AND b.image_uuid='$direct' AND a.source_revision=1 AND a.source_hash=b.content_hash
             AND pb.parent_grant_id=original.direct_grant_id
             AND NOT EXISTS(SELECT 1 FROM marketing_derivative_root_revocation u WHERE u.grant_id=pb.parent_grant_id)
             AND ((g.grant_id='$old_grant' AND d.decided_by=103 AND proof.decision_id IS NULL
                         AND x.revoked_by=105 AND x.revocation_id='$actual_revocation' AND c.image_uuid='$child_one')
                  OR (g.grant_id='$new_grant' AND d.decided_by=105 AND proof.decided_by=105
                         AND x.revocation_id IS NULL AND c.image_uuid IN('$child_two','$child_three')))
          ORDER BY g.grant_id,c.image_uuid"
        sale_mysql_root bk_marketing -e "$derivative_sql" > "$w/derivative-manager.before"
        hr_site_tail_count derivative-manager-physical 3 "$(wc -l < "$w/derivative-manager.before" | tr -d '[:space:]')"
    fi
    local studio_audit_sql="SELECT event_type,event_id,id,IFNULL(content,''),metadata_json FROM agent_event_audit
        WHERE session_id='formal-studio-domain-session' AND task_id='formal-studio-domain-run'
          AND deleted=0 AND event_type IN('supervisor.draft.saved','supervisor.draft.waiting_human','supervisor.draft.failed','supervisor.draft.approved')
        ORDER BY id"
    local studio_command_sql="SELECT r.run_id,r.actor_id,r.session_id,c.request_id,c.required_operation,
           SHA2(c.result_json,256),JSON_UNQUOTE(JSON_EXTRACT(c.result_json,'$.status'))
        FROM agent_supervised_draft_workflow r JOIN agent_supervised_draft_command c ON c.run_id=r.run_id
        WHERE r.run_id='formal-studio-domain-run' AND r.actor_id='105' AND r.session_id='formal-studio-domain-session'
          AND r.active_request_id IS NULL AND c.request_id IN('domain-studio-save','domain-studio-submit','domain-studio-return')
          AND c.result_json IS NOT NULL ORDER BY c.request_id"
    if [[ "${hr_studio_domain_probe:-0}" == 1 ]]; then
        sale_mysql_root bk_agent -e "$studio_command_sql" > "$w/studio-approval-commands.before"
        hr_site_tail_count studio-approval-commands 'FAILED,SAVED,WAITING_HUMAN'             "$(cut -f7 "$w/studio-approval-commands.before" | paste -sd,)"
        sale_mysql_root bk_agent -e "$studio_audit_sql" > "$w/studio-approval-events.before"
        hr_site_tail_count studio-approval-events 3 "$(wc -l < "$w/studio-approval-events.before" | tr -d '[:space:]')"
        hr_site_tail_count studio-approval-event-types 'supervisor.draft.saved,supervisor.draft.waiting_human,supervisor.draft.failed'             "$(cut -f1 "$w/studio-approval-events.before" | paste -sd,)"
        hr_site_tail_count studio-rejection-history 1 "$(sale_mysql_root bk_marketing -e "
            SELECT COUNT(*) FROM marketing_derivative_application a
            JOIN marketing_derivative_decision d ON d.application_id=a.application_id AND d.outcome='REJECT' AND d.decided_by=105
            JOIN marketing_derivative_application n ON n.prior_decision_id=d.decision_id AND n.source_uuid=a.source_uuid
                AND n.requester_id=a.requester_id AND n.requested_use<>a.requested_use
            JOIN marketing_derivative_decision nd ON nd.application_id=n.application_id AND nd.outcome='APPROVE' AND nd.decided_by=105
            JOIN marketing_hr_direct_source_responsibility h ON BINARY h.image_uuid=BINARY a.source_uuid
                AND h.case_ref='$ref' AND h.case_version=$version AND h.author_user=103 AND h.manager_user=105
            WHERE a.requester_id=216")"
    fi
    local generated_sql=""
    if [[ -n "$first_image_sql" ]]; then
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" generated-warm-material
        local artifact
        artifact="$(cat "$w/first-image-model-artifact-id")"
        [[ "$artifact" =~ ^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$ ]]
        # 外部模型不在本轮；只把已由实际 Memory 接收的合成产物 ID 放入模型完结检查点。
        # 不写用户/权限/会话归属，不写营销业务稿或原交接证据；原案已 COMPLETE。
        sale_mysql_root bk_agent <<SQL
INSERT INTO agent_workflow_checkpoint(task_id,session_id,trace_id,workflow_status,selected_agent_id,snapshot_json)
 SELECT 'formal-first-image-model-output',s.session_id,'formal-first-image-model-output-trace','COMPLETED','marketing-agent',
        JSON_OBJECT('sessionId',s.session_id,'taskId','formal-first-image-model-output','traceId','formal-first-image-model-output-trace',
          'userId',s.user_id,'userMessage','隔离合成营销代理输出','workflowStatus','COMPLETED','selectedAgentId','marketing-agent',
          'sharedContext',JSON_OBJECT(),'handoffHistory',JSON_ARRAY(),'artifactIds',JSON_ARRAY('$artifact'))
 FROM bk_memory.session_shared_memory s
 WHERE s.session_id='formal-first-image-generated-session' AND s.user_id='105' AND s.deleted=0
  AND EXISTS(SELECT 1 FROM bk_memory.task_artifact_memory a WHERE a.artifact_id='$artifact'
     AND a.session_id=s.session_id AND a.task_id='formal-first-image-model-output' AND a.agent_id='marketing-agent' AND a.version_no=1 AND a.deleted=0)
  AND EXISTS(SELECT 1 FROM bk_marketing.marketing_hr_case_version v
     WHERE v.case_ref='$ref' AND v.version_no=$version AND v.phase='COMPLETE');
SQL
        [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_workflow_checkpoint WHERE task_id='formal-first-image-model-output'")" == 1 ]]
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" generated-warm-save
        generated_sql="SELECT d.content_id,d.current_revision,d.owner_user_id,d.active_review_task_id,v.content_hash,
             SHA2(JSON_UNQUOTE(JSON_EXTRACT(v.draft_json,'$.body')),256),SHA2(v.listing_snapshot_json,256),r.request_hash
            FROM marketing_hr_workflow_save_origin o
            JOIN marketing_workflow_draft d ON d.content_id=o.content_id AND d.owner_user_id=o.author_user_id
              AND d.current_revision=o.revision_no
            JOIN marketing_workflow_draft_revision v ON v.content_id=d.content_id AND v.revision_no=d.current_revision
              AND v.content_hash=o.content_hash
            JOIN marketing_workflow_draft_receipt r ON r.task_id=o.task_id AND r.request_message_id=o.continuation_id
              AND r.request_hash=o.continuation_digest
            JOIN bk_memory.task_artifact_memory a ON a.artifact_id='$artifact' AND a.agent_id='marketing-agent'
              AND CAST(JSON_UNQUOTE(JSON_EXTRACT(a.content_json,'$.draftText')) AS BINARY)=CAST(JSON_UNQUOTE(JSON_EXTRACT(v.draft_json,'$.body')) AS BINARY)
            WHERE o.run_id='formal-first-image-generated-save' AND o.author_user_id=105 AND o.revision_no=1
              AND d.active_review_task_id IS NULL"
        sale_mysql_root bk_marketing -e "$generated_sql" > "$w/generated-draft.before"
        [[ "$(wc -l < "$w/generated-draft.before")" == 1 ]]
    fi
    stop_packaged_apps
    kill "$redis_pid"
    wait "$redis_pid" || true
    redis_pid=
    [[ ! -e "$w/dump.rdb" && ! -e "$w/appendonlydir" ]]
    restart_sale_mysql
    start_sale_redis cold
    app_stage=-hr-linked-cold
    hr_launch_all_linked_cold
    hr_read_linked_cold cold
    diff -q "$w/linked.receipts" <(sale_mysql_root bk_marketing -e "$query")
    if [[ "$home_count" == 2 ]]; then hr_verify_exact_linked_listings "$ref" "$version"; fi
    if [[ "${hr_multimember_probe:-0}" == 1 ]]; then
        diff -q "$w/linked.bundle" <(sale_mysql_root -e "$bundle_q")
    fi
    diff -q "$w/linked.before" <(hr_linked_immutable_source)
    if [[ "$hr_role111_capacity" == 1 ]]; then hr_capacity111_assert_case "$ref" "$version" 103 105 403 2; fi
    if [[ -f "$w/customer-role111-native" ]]; then
        diff -q "$w/role111-private.before" <(sale_mysql_root -e "$role111_q")
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_draft_image_share')" == 0 ]]
        if [[ "$hr_role111_capacity" == 1 ]]; then
            diff -q "$w/role111-generated.before" <(sale_mysql_root -e "$role111_generated_q")
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_draft_image_publication p JOIN marketing_hr_image_origin o ON o.image_uuid=p.image_uuid WHERE o.author_user=103")" == 0 ]]
            echo CUSTOMER_ROLE111_NATIVE_CAPACITY_PHYSICAL_66_PRIVATE_MEMBERS_ORIGINAL_UNCHANGED_COLD_ZERO_PUBLICATION_OK
        fi
        echo CUSTOMER_ROLE111_NATIVE_PHYSICAL_BOTH_IDLE_PRIVATE_SAME_CASE_RECEIPTS_COLD_OK
    fi
    [[ "$(sale_mysql_root bk_marketing -e "$original")" == "$hash" ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_workflow_draft_approval')" == "$((${hr_store_original_review_probe:-0}+site_count+hr_v2_publication_probe))" ]]
    if [[ "$hr_v2_publication_probe" == 1 ]]; then hr_v2_assert_original_queue; fi
    if [[ "$site_count" == 1 ]]; then
        diff -q "$w/site-loss.next-day.before" <(sale_mysql_root bk_marketing -e "$loss_query")
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt')" == 0 ]]
        echo HR_V2_SITE_NATIVE_COLD_MYSQL_AND_FOUR_DOMAIN_ORIGINAL_HISTORY_OK
    fi
    hr_assert_internal_mq
    if [[ -n "$first_image_sql" ]]; then
        diff -q "$w/first-image.before" <(sale_mysql_root bk_marketing -e "$first_image_sql")
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt')" == 0 ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
        echo STUDIO_V2_FIRST_IMAGE_NATIVE_COLD_PHYSICAL_ORIGINAL_VERSION_HASH_DEADLINE_OK
        [[ -n "$generated_sql" ]]
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" generated-cold-replay
        diff -q "$w/generated-draft.before" <(sale_mysql_root bk_marketing -e "$generated_sql")
        echo STUDIO_V2_GENERATED_NATIVE_COLD_PHYSICAL_ONE_SAVE_NO_REVIEW_OK
    fi
    if [[ "${hr_studio_domain_probe:-0}" == 1 ]]; then
        diff -q "$w/studio-approval-events.before" <(sale_mysql_root bk_agent -e "$studio_audit_sql")
        diff -q "$w/studio-approval-commands.before" <(sale_mysql_root bk_agent -e "$studio_command_sql")
        echo STUDIO_DOMAIN_NATIVE_COLD_ORIGINAL_SSE_LEDGER_NO_DUPLICATE_OK
    fi
    if [[ -n "$derivative_sql" ]]; then
        diff -q "$w/derivative-manager.before" <(sale_mysql_root bk_marketing -e "$derivative_sql")
        [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT((SELECT COUNT(*) FROM marketing_publication_delivery_attempt),':',(SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt))")" == 0:0 ]]
        echo CREATION_GRANT_NATIVE_COLD_EXACT_MANAGER_AND_THREE_CHILDREN_ZERO_SEND_OK
    fi
    [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_publication_command')" == 0 ]]
    if [[ "${hr_repeat_visibility_only:-0}" == 1 ]]; then
        # 只核首案实际业务读。此分支不发起 B→C，不把此结果当作连续移交验收。
        for a in "$logs/marketing.log" "$logs/marketing$app_stage.log"; do
            grep -Eq 'HR_ISOLATED_VISIBILITY_CHECK domain=CUSTOMER read_ms=[0-9]+ verify_and_sign_ms=[0-9]+ total_ms=[0-9]+' "$a"
        done
        echo HR_REPEAT_VISIBILITY_ONLY_REAL_WARM_COLD_WITHOUT_RETRIES_OK
        return
    fi
    if [[ "${hr_repeat_probe:-0}" == 1 ]]; then
        verify_repeat_linked_hr "$ref"
        return
    fi
    if [[ "$hr_combined_probe" == 1 ]]; then
        if [[ "${hr_multimember_probe:-0}" == 1 || -f "$w/customer-role111-native" ]]; then
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_mixed_claim WHERE case_ref='$ref' AND version_no=$version")" == 0 ]]
        else
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_mixed_claim m JOIN marketing_hr_case_domain_receipt d ON d.case_ref=m.case_ref AND d.version_no=m.version_no AND d.receipt_id=m.domain_effect AND d.domain_name='MARKETING' AND d.effect_name='EFFECTIVE' WHERE m.case_ref='$ref' AND m.version_no=$version AND m.image_effect<>m.draft_effect")" == 1 ]]
        fi
        python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" combined-actions
        hr_site_tail_count transfer-corrections "$save_count" "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_transfer_correction_day_store_origin WHERE actor_user_id=105 AND current_store_org_id=881")"
        hr_site_tail_count transfer-originals "$save_count" "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_return WHERE evidence_revision=1')"
        if [[ "${hr_multimember_probe:-0}" == 1 ]]; then
            hr_site_tail_count signing-responsibilities 2 "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_signing_followup WHERE case_ref='$ref' AND version_no=$version AND original_actor=103 AND next_actor=105 AND effect_id IS NOT NULL")"
            hr_site_tail_count transfer-responsibilities 2 "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_transfer_handler WHERE case_ref='$ref' AND version_no=$version AND original_actor=103 AND next_actor=105 AND effect_id IS NOT NULL")"
        fi
        hr_assert_internal_mq
        if [[ "$hr_station_rights_probe" == 1 ]]; then
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_mixed_claim m JOIN marketing_hr_direct_source_responsibility h ON h.case_ref=m.case_ref AND h.case_version=m.version_no AND h.image_uuid=m.direct_uuid AND h.effect_receipt=m.direct_effect WHERE m.case_ref='$ref' AND m.version_no=$version AND h.author_user=103 AND h.manager_user=105")" == 1 ]]
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_signing_followup WHERE case_ref='$ref' AND version_no=$version AND original_actor=103 AND next_actor=105 AND effect_id IS NOT NULL")" == 1 ]]
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_direct_source_decision WHERE decided_by=105")" == "$((1+${hr_studio_domain_probe:-0}))" ]]
            if [[ "${hr_derivative_manager_probe:-0}" == 1 ]]; then
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_derivative_root_revocation WHERE revoked_by IN(105,215)')" == 1 ]]
            else
                [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_derivative_root_revocation WHERE revoked_by IN(105,215)")" == 2 ]]
            fi
            if [[ "${hr_dual_pending_probe:-0}" == 1 ]]; then
                [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_signing_collab_registration_day_store_origin o JOIN listing_signing_primary_hold h ON h.signing_id=o.signing_id AND h.hold_id=o.hold_id JOIN listing_signing_approval a ON a.signing_id=o.signing_id AND a.hold_id=h.hold_id JOIN listing_signing_registration r ON r.signing_id=o.signing_id JOIN listing_hr_signing_followup f ON f.signing_id=o.signing_id WHERE f.next_actor=105 AND f.original_actor=103 AND r.actor_user_id=103 AND a.actor_user_id=106 AND r.status='APPROVED'")" == 1 ]]
                [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_hr_collaboration_buyer_decision')" == 0 ]]
                echo HR_ORIGINAL_DUAL_REGISTERED_SELLER_ONLY_SAME_CASE_COLD_ACTUAL_INDEPENDENT_REVIEW_OK
            fi
            if [[ "${hr_derivative_manager_probe:-0}" != 1 ]]; then
                echo HR_STATION_RIGHTS_REAL_REVOKED_AFTER_COMMIT_NO_REVIVAL_AND_COLD_SIGNING_OK
            fi
        fi
        if [[ "${hr_shared_root_probe:-0}" == 1 ]]; then
            hr_site_tail_count original-root-managers "$((1+${hr_multimember_probe:-0}))" "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_direct_source_responsibility WHERE case_ref='$ref' AND case_version=$version AND source_kind='ORIGINAL' AND source_revision=2 AND author_user=103 AND manager_user=105 AND effect_receipt IS NOT NULL")"
            hr_site_tail_count original-image-grant-revoked 1 "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_publication_work_grant_proof WHERE granted_by_user_id=103 AND revoked_by_user_id=105")"
            # 6.5 的原授权与重授权和图库作品共用授权账本，撤权保留原行。
            hr_site_tail_count work-grants-total "$((3+3*${hr_legacy_work_grant_probe:-0}+2*site_count))" \
                "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_work_grant')"
            hr_site_tail_count direct-source-revocations 2 "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_derivative_root_revocation WHERE revoked_by=105")"
            if [[ "$site_count" == 1 ]]; then
                hr_site_tail_count legacy-queue-attempts 0 "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')"
            fi
            hr_assert_internal_mq
            if [[ "$site_count" == 1 ]]; then
                # 两笔真实站内受理是本轮展示的原件，不是投递；按暖机返回编号和原任务回执核对。
                local site_affected site_unaffected
                read -r site_affected site_unaffected < <(python3 - "$w/hr-full-data" <<'PY'
import json, sys, uuid
from pathlib import Path
site=json.loads(Path(sys.argv[1]).read_text())['site_display']
apps=[str(uuid.UUID(site[side]['app'])) for side in ('affected','unaffected')]
assert apps[0]!=apps[1]
print(*apps)
PY
                )
                hr_site_tail_count exact-body-grants 2:1:1 "$(sale_mysql_root bk_marketing -e "SELECT CONCAT(COUNT(*),':',COALESCE(SUM(
                    g.grant_id=l.loss_grant_id AND g.grant_id=m.original_grant_id AND g.revoked_at_ms=l.loss_ms
                    AND p.revoked_at_ms=l.loss_ms AND p.revoked_by_user_id=214),0),':',COALESCE(SUM(
                    g.grant_id<>l.loss_grant_id AND g.valid_from_ms>=l.loss_ms AND g.revoked_at_ms IS NULL
                    AND p.revoked_at_ms IS NULL AND p.revoked_by_user_id IS NULL),0))
                    FROM marketing_v2_publication_site_display d
                    JOIN marketing_v2_publication_site_material m ON m.display_id=d.display_id AND m.position_no=0
                    JOIN marketing_v2_publication_site_loss l ON l.display_id=m.display_id AND l.position_no=m.position_no
                    JOIN marketing_publication_work_grant g ON g.work_uuid=m.work_uuid AND g.company_id=50
                        AND g.approver_user_id=214 AND g.grantee_user_id=103 AND g.channel='XIAOHONGSHU' AND g.expires_at_ms IS NULL
                    JOIN marketing_publication_work_grant_proof p ON p.grant_id=g.grant_id AND p.company_id=g.company_id
                        AND p.granted_by_user_id=g.approver_user_id
                        AND CAST(p.grant_source_ref AS BINARY)=CAST(CONCAT('body:',m.source_sha256) AS BINARY)
                    WHERE d.application_id='$site_affected'")"
                hr_site_tail_count application-total 2 "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_application')"
                hr_site_tail_count exact-accepted-original-applications 2 "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_v2_publication_application a
                    JOIN marketing_v2_publication_site_origin o ON o.application_id=a.application_id AND o.company_id=a.company_id AND o.author_id=a.applicant_user_id
                    JOIN marketing_v2_publication_site_display d ON d.application_id=o.application_id
                    JOIN marketing_workflow_draft_task t ON t.task_id=o.application_task_id AND t.owner_user_id=o.author_id
                    WHERE a.company_id=50 AND a.state='ACCEPTED' AND d.publisher_id=228
                    AND t.action_name='marketing.publication.apply-v2' AND t.stage='DONE'
                    AND ((a.application_id='$site_affected' AND o.author_id=103 AND o.original_store=881 AND t.run_id='hr-linked-store-draft-second')
                      OR (a.application_id='$site_unaffected' AND o.author_id=214 AND o.original_store=882 AND t.run_id='hr-v2-station-other-author'))
                    AND EXISTS (SELECT 1 FROM marketing_workflow_draft_receipt r WHERE r.task_id=t.task_id
                        AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.status'))='SUCCEEDED'
                        AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.state'))='ACCEPTED'
                        AND CAST(JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.accepted.applicationId')) AS BINARY)=CAST(a.application_id AS BINARY))")"
                hr_site_tail_count v2-queue-attempts 0 "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt')"
            else
                [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_v2_publication_application")" == 0 ]]
            fi
            diff -q "$w/linked.before" <(hr_linked_immutable_source)
            echo HR_SHARED_BOTH_PERMISSION_PROOFS_ORIGINAL_PRESERVED_FOUR_EFFECTIVE_ZERO_CHANNEL_OK
        fi
        if [[ "${hr_legacy_work_grant_probe:-0}" == 1 ]]; then
            python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" workgrant-legacy-cold
            hr_legacy_work_grant_snapshot > "$w/workgrant-legacy.after"
            diff -q "$w/workgrant-legacy.before" "$w/workgrant-legacy.after"
            echo WORK_GRANT_NATIVE_PHYSICAL_COLD_PARITY_ZERO_APPLICATION_AND_SEND_OK
        fi
        if [[ "${hr_multimember_probe:-0}" == 1 ]]; then echo HR_FORMAL_V2_ALL_JOINT_MEMBERS_AND_FOUR_RECEIPTS_COLD_OK; fi
        if [[ "$home_count" == 2 ]]; then echo HR_FORMAL_TWO_ACTIVE_LISTINGS_DISTINCT_LINKED_STORE_PAIRS_AND_ORIGINALS_COLD_OK; fi
        if [[ "${hr_store_continuation_probe:-0}" == 1 ]]; then
            local old_store_agent
            old_store_agent="SELECT run_id,actor_id,active_request_id,HEX(SHA2(state_json,256)) FROM agent_supervised_draft_workflow WHERE run_id IN ('hr-linked-store-draft','hr-linked-store-draft-second') ORDER BY run_id"
            sale_mysql_root bk_agent -e "$old_store_agent" > "$w/hr-exact-old-store-runs.before"
            python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" store-continuation
            diff -q "$w/hr-exact-old-store-runs.before" <(sale_mysql_root bk_agent -e "$old_store_agent")
            hr_site_tail_count successor-own-approval 1 "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_workflow_draft_approval WHERE owner_user_id=105 AND revision_no=1")"
            hr_site_tail_count other-original-approvals "$((${hr_store_original_review_probe:-0}+site_count))" "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_workflow_draft_approval WHERE owner_user_id<>105")"
            hr_assert_internal_mq
            [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_publication_command')" == 0 ]]
            echo HR_FORMAL_STORE_CONTINUATION_COLD_NEW_AUTHORED_APPROVAL_ZERO_CHANNEL_AND_OLD_RECEIPTS_OK
            if [[ "${hr_store_original_review_probe:-0}" == 1 ]]; then
                echo HR_FORMAL_ORIGINAL_WAITING_AND_APPROVED_COLD_NEW_BROKER_OWN_WORKFLOW_ZERO_EXTERNAL_OK
            fi
        fi
        if [[ "$completed_count" == 1 ]]; then
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_hr_completed_trade_receipt WHERE case_ref='$ref' AND version_no=$version AND effect_id IS NOT NULL")" == 1 ]]
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_trade_draft_handler WHERE case_ref='$ref' AND case_version=$version AND receiver_user_id=105")" == "$trade_draft_count" ]]
            python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" trade-continuation
            [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_trade_draft_continuation WHERE case_ref='$ref' AND case_version=$version AND actor_id=105")" == 1 ]]
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_transfer_completion")" == 1 ]]
            hr_assert_internal_mq
            echo HR_FORMAL_NATIVE_COMPLETED_TRADE_EXACT_ACTIVE_RECEIVER_NEW_DRAFT_AND_NO_EXTERNAL_OK
        fi
        echo HR_COMBINED_REAL_SUCCESSOR_NATIVE_COLD_ACTIONS_OK
    else
        echo HR_LINKED_NATIVE_STATION_NO_RESUME_NO_SEND_COLD_ORIGINAL_AND_FOUR_RECEIPTS_OK
    fi
}
