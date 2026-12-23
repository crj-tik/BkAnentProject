# 只用于 --studio-protected-assets；复用已经明确隔离的 Gateway/Auth/MySQL/Redis 运行器。
studio53_prepare() {
    local grants pw other
    [[ "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_info')" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_private_image_import')" == 0 ]]
    [[ "$(sale_mysql_root bk_interview -e 'SELECT COUNT(*) FROM interview_asset')" == 0 ]]
    # 基础动作来自登录后的签名上下文，不重新启用目录或挂角色；领域本人校验仍照常。
    # 仅将现行仍受限的两项动作显式配置给本轮两个合成身份，用同门店非资源本人做真实负例。
    grants="$(sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role(id,role_code,role_name) VALUES
 (87007323,'PILOT_STUDIO53_SELF','隔离本人资料');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 87007323,permission_code FROM auth_permission WHERE active=1 AND permission_code IN
 ('interview.asset.submit','marketing.draft.write.own');
INSERT INTO auth_user_role(user_id,role_id) VALUES
 (87007301,87007323),(87007302,87007323);
SELECT CONCAT_WS(':',
 (SELECT GROUP_CONCAT(permission_code ORDER BY permission_code) FROM auth_role_permission WHERE role_id=87007323),
 (SELECT COUNT(*) FROM auth_permission WHERE active=0 AND permission_code IN
  ('agent.workflow.read','compare.report.create','compare.report.read.own','interview.initiate','listing.read')),
 (SELECT COUNT(*) FROM auth_role_permission WHERE permission_code IN
  ('agent.workflow.read','compare.report.create','compare.report.read.own','interview.initiate','listing.read')),
 (SELECT COUNT(*) FROM auth_user_role WHERE user_id IN (87007301,87007302) AND role_id=87007323 AND active=1));
SQL
)"
    [[ "$grants" == 'interview.asset.submit,marketing.draft.write.own:5:0:2' ]] || {
        echo 'STUDIO53_NATIVE_EXACT_EXISTING_PERMISSIONS_NOT_READY' >&2
        return 1
    }
    echo STUDIO53_NATIVE_EXACT_EXISTING_PERMISSIONS_READY
    sale_mysql_root bk_listing <<'SQL'
INSERT INTO listing_info(id,broker_id,owner_user_id,title,address,layout,area,total_price,status,version)
VALUES
 (87007311,87007301,87007301,'STUDIO53_SYNTHETIC_A','合成地址甲','2室',80,100,'ON_SALE',1),
 (87007312,87007301,87007301,'STUDIO53_SYNTHETIC_B','合成地址乙','3室',96,120,'ON_SALE',2);
SQL
    studio53_marketing_rpc="$(python3 -c 'import socket; s=socket.socket(socket.AF_INET6); s.bind(("::1", 0)); print(s.getsockname()[1])')"
    [[ "$studio53_marketing_rpc" =~ ^[1-9][0-9]+$ ]]
    for other in "$authrpc" "$agentrpc" "$platformrpc" "$listingrpc" "$gwrpc"; do
        [[ "$studio53_marketing_rpc" != "$other" ]] || return 64
    done
    pw="$(openssl rand -hex 32)"
    sale_mysql_root <<SQL
CREATE USER 'bk_interview53'@'127.0.0.1' IDENTIFIED BY '$pw';
GRANT SELECT,INSERT,UPDATE,DELETE ON bk_interview.* TO 'bk_interview53'@'127.0.0.1';
SQL
    studio53_audiences=', marketing-content-service, interview-service'
    studio53_gateway_audiences="      listings: listing-master-service
      marketing-content-service: marketing-content-service
      interview-service: interview-service"
    studio53_gateway_routes="            - id: listings
              uri: http://127.0.0.1:$listingport
              predicates: [Path=/listings/**]
            - id: marketing-content-service
              uri: http://127.0.0.1:$viteport
              predicates: [Path=/marketing/**]
            - id: interview-service
              uri: http://127.0.0.1:$platformport
              predicates: [Path=/interviews/**]"
    cat > "$w/interview53.yml" <<YML
spring:
  datasource:
    username: bk_interview53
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
    private-key-file: $w/platform.pem
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  memory:
    key-id: interview-rehearsal
    private-key-file: $w/platform.pem
YML
    cat > "$w/marketing53.yml" <<YML
spring:
  ai:
    alibaba:
      a2a:
        server:
          enabled: false
    mcp:
      server:
        enabled: false
marketing:
  authorization:
    enabled: true
    audience: marketing-content-service
    authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
  campaign:
    mode: SIMULATED
    dispatch-enabled: false
    publication-mq:
      enabled: false
    xiaohongshu:
      login:
        enabled: false
      delivery:
        enabled: false
service:
  identity:
    key-id: marketing-rehearsal
    private-key-file: $w/gateway.pem
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  memory:
    key-id: marketing-rehearsal
    private-key-file: $w/gateway.pem
YML
}
studio53_apps() {
    local stage="$1"
    local -a mkt_unused
    mapfile -t mkt_unused < <(unused_review_rpcs ListingMasterRpcService ListingBusinessSourceRpcService MediaWorkerRpcService MemoryRpcService NotificationRpcService)
    # 不启用外部模型、渠道、归档、复盘或泛媒体。所有未用消费者固定到不可用的回环地址。
    boot listing listing-master-service "$listingport" "$listingrpc" "$stage" "${auth_rpc_args[@]}" "${listing_unused_rpc_args[@]}" \
      "--spring.config.location=file:$w/listing.yml,file:$w/listing-db.yaml" "--spring.datasource.url=$listingdb"
    wait_http listing "$listingport" /listings/health
    boot marketing marketing-content-service "$viteport" "$studio53_marketing_rpc" "$stage" "${auth_rpc_args[@]}"       "${mkt_unused[@]}" "$unused_memory_ref" "$no_nacos_a2a" \
      "--spring.config.location=file:$w/marketing53.yml,file:$w/marketing-db.yaml" "--spring.datasource.url=$marketingdb"
    wait_http marketing "$viteport" /actuator/health/liveness
    boot interview interview-service "$platformport" "$platformrpc" "$stage" "${auth_rpc_args[@]}" "$unused_memory_ref" \
      "$no_nacos_a2a" "--spring.config.location=file:$w/interview53.yml"
    wait_http interview "$platformport" /actuator/health/liveness
    boot agent agent-service "$agentport" "$agentrpc" "$stage" "${auth_rpc_args[@]}" "${agent_unused_rpc_args[@]}" \
      "--spring.datasource.url=$agentdb" "--spring.config.location=file:$w/agent.yml,file:$w/agent-db.yaml"
    wait_http agent "$agentport" /agent/health
}
studio53_snapshot() {
    sale_mysql_root bk_marketing -e "SELECT owner_user_id,request_id,image_uuid,content_hash,SHA2(png_bytes,256)
       FROM marketing_private_image_import ORDER BY image_uuid;"
    sale_mysql_root bk_interview -e "SELECT id,case_id,source,visibility,publication_revision,content_revision,content_hash
       FROM interview_asset ORDER BY id;"
    sale_mysql_root bk_agent -e "SELECT s.source_artifact_id,s.owner_id,r.version_no,SHA2(r.content_json,256)
       FROM studio_artifact_series s JOIN studio_artifact_revision r ON s.series_id=r.series_id ORDER BY s.series_id,r.version_no;"
}
studio53_run() {
    local wid sid
    local -a probe=(python3 "$p/packaged-studio53-native.py")
    studio53_apps warm
    "${probe[@]}" "$w" "$gwport" warm | tee "$logs/studio53-warm.log"
    read -r wid sid < "$w/studio53-work"
    [[ "$wid" =~ ^[a-f0-9-]{36}$ && "$sid" =~ ^[a-f0-9-]{36}$ ]]
    # 仅模拟一条当时格式的 Studio 历史已入库行，并锁定真实签名创建的工作归属；
    # 不模拟域文件授权、不插媒体队列或成交事实。
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM studio_work WHERE work_id='$wid' AND session_id='$sid' AND owner_id='87007301'")" == 1 ]]
    sale_mysql_root bk_agent <<SQL
INSERT INTO studio_artifact_series(series_id,work_id,owner_id,source_artifact_id,artifact_type,schema_version,title,current_version,created_at_ms,updated_at_ms)
VALUES ('studio53-legacy-series','$wid','87007301','studio53-original-memory-source','text.result','1.0','合成原历史',1,1,1);
INSERT INTO studio_artifact_revision(revision_id,series_id,version_no,context_revision,origin,content_json,sources_json,dependencies_json,created_at_ms)
VALUES ('studio53-legacy-revision','studio53-legacy-series',1,1,'AGENT',
 '{"body":"SYNTHETIC_OLD_PROVIDER","data":{"videoUrl":"https://private-media.example.invalid/sample.png","status":"SUCCESS","mediaTaskId":"private-native-id"}}','{"refs":[]}','{}',1);
SQL
    "${probe[@]}" "$w" "$gwport" history | tee "$logs/studio53-history.log"
    studio53_snapshot > "$w/studio53-before.tsv"
    stop_one agent
    stop_one interview
    stop_one marketing
    stop_one listing
    restart_sale_mysql
    studio53_apps cold
    "${probe[@]}" "$w" "$gwport" cold | tee "$logs/studio53-cold.log"
    diff -q "$w/studio53-before.tsv" <(studio53_snapshot)
    [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT_WS(':',
          (SELECT COUNT(*) FROM marketing_private_image_import WHERE owner_user_id=87007301 AND content_hash=SHA2(png_bytes,256)),
          (SELECT COUNT(*) FROM marketing_draft_image_publication),
          (SELECT COUNT(*) FROM marketing_v2_publication_application),
          (SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt))")" == 1:0:0:0 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_asset WHERE source='UPLOAD' AND visibility='PRIVATE' AND publication_revision=0")" == 1 ]]
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM studio_artifact_series WHERE series_id='studio53-legacy-series' AND artifact_type='text.result'")" == 1 ]]
    # 比较来源版按实际投影摘要计算，不等于营销工作流的 listing-v<行版本>。
    [[ "$(sale_mysql_root bk_listing -e "UPDATE listing_info SET version=version+1 WHERE id=87007312 AND owner_user_id=87007301 AND version=2 AND area=96; SELECT ROW_COUNT();")" == 1 ]]
    "${probe[@]}" "$w" "$gwport" same-facts | tee "$logs/studio53-same-facts.log"
    # 只在隔离环境精确改变原第二套的有效对比面积；另一套、所有历史原件保持不变。
    [[ "$(sale_mysql_root bk_listing -e "UPDATE listing_info SET area=97,version=version+1 WHERE id=87007312 AND owner_user_id=87007301 AND version=3 AND area=96; SELECT ROW_COUNT();")" == 1 ]]
    "${probe[@]}" "$w" "$gwport" drift | tee "$logs/studio53-drift.log"
    diff -q "$w/studio53-before.tsv" <(studio53_snapshot)
    echo STUDIO53_NATIVE_COLD_EXACT_DOMAIN_AND_HISTORY_FACTS_WITHOUT_PUBLICATION_OK
}
