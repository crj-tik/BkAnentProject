# 只为真实 SAVE 验收补齐本机 Agent/Memory、Redis 与 A2A 配置。
prepare_live_sale_schema() {
    sed -E '/^USE /d; s/ CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+//g; s/\) ENGINE=InnoDB[^;]*;/);/'   sql/migrations/20261026_authorization_execution_binding.sql > "$w/auth-binding.sql"
    "${java_local[@]}" -cp "$cp" org.h2.tools.RunScript -url "$db" -user sa -script "$w/auth-binding.sql" >> "$logs/seed.log" 2>&1
}

prepare_live_sale_databases() {
    agentdb="jdbc:h2:file:$w/agent;MODE=MySQL"
    memorydb="jdbc:h2:file:$w/memory;MODE=MySQL"
    for dbfile in listing marketing; do
        sed -E 's/ CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+//g; s/\) ENGINE=InnoDB[^;]*;/);/' \
          sql/migrations/20261026_a2a_task_authorization.sql >> "$w/$dbfile.sql"
    done
    for migration in 20261203_supervised_draft_workflow 20261004_supervisor_orchestration 20261204_supervised_publication_workflow; do
        sed -E '/^USE /d; s/ CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+//g; s/\) ENGINE=InnoDB[^;]*;/);/' "sql/migrations/$migration.sql" >> "$w/agent.sql"
    done
    for t in agent_async_task agent_async_workflow agent_event_audit; do
        sed -n "/^CREATE TABLE IF NOT EXISTS $t (/,/^)/p" sql/migrations/20261013_mysql_init_bootstrap.sql |
          sed -E 's/\) ENGINE=InnoDB[^;]*;/);/' >> "$w/agent.sql"
    done
    sed -n '/^CREATE TABLE IF NOT EXISTS session_shared_memory (/,/^)/p' sql/migrations/20261013_mysql_init_bootstrap.sql |
        sed -E 's/\) ENGINE=InnoDB[^;]*;/);/' > "$w/memory.sql"
}

start_live_sale_dependencies() {
    redis_input="${BK_SALE_REDIS_SERVER:?指定本机已验签 Redis 可执行文件}"
    # 某些发行包通过 argv[0] 在同一二进制里选择 redis-server/redis-check-rdb。
    redis_bin="$(realpath "$(dirname "$redis_input")")/$(basename "$redis_input")"
    [[ -x "$redis_bin" && -f "$redis_bin" && "$(basename "$redis_bin")" == redis-server ]]
    redis_writer="$(openssl rand -hex 32)"
    redis_reader="$(openssl rand -hex 32)"
    memory_secret="$(openssl rand -hex 32)"
    principal_secret="$(openssl rand -hex 32)"
    cat > "$w/redis.conf" <<REDIS
    bind 127.0.0.1
    port $redisport
    protected-mode yes
    save ""
    appendonly no
    dir $w
    user default off
    user authz-writer on >$redis_writer ~authz:*:head ~authz:*:snapshot:* ~authz:*:fence ~authz:{active}:actors &authz:versions +eval +evalsha +time +hmget +get +exists +set +expireat +hset +zremrangebyscore +zscore +zcard +zadd +expire +zrange +publish +ping +hello +client|setname
    user agent-authz-reader on >$redis_reader ~authz:*:head &authz:versions +get +mget +subscribe +unsubscribe +ping +hello +client|setname
REDIS
    if [[ "${ucid45_pure_role:-0}" == 1 ]]; then
        local ucid45_token_redis ucid45_token_signing
        ucid45_token_redis="$(openssl rand -hex 32)"
        ucid45_token_signing="$(openssl rand -hex 48)"
        printf 'user ucid45-token on >%s ~auth:token:revoked:* +exists +set +ping +hello +client|setname\n' \
            "$ucid45_token_redis" >> "$w/redis.conf"
        # 仅本轮旧/新/离线 Auth 共用同一回环吊销源；不扩大 authz 写入账号的 ACL。
        cat > "$w/auth-ucid-role-token.yaml" <<TOKEN
spring:
  data:
    redis:
      host: 127.0.0.1
      port: $redisport
      username: ucid45-token
      password: $ucid45_token_redis
auth:
  token:
    secret: $ucid45_token_signing
    allow-random-secret: false
    revocation:
      provider: redis
TOKEN
        chmod 600 "$w/auth-ucid-role-token.yaml"
    fi
    start_sale_redis warm
    openssl req -x509 -newkey rsa:2048 -nodes -keyout "$w/proxy.key" -out "$w/proxy.pem" -days 1 \
      -subj /CN=127.0.0.1 -addext subjectAltName=IP:127.0.0.1 >"$logs/proxy-cert.log" 2>&1
    "${JAVA_HOME:+$JAVA_HOME/bin/}keytool" -importcert -storetype PKCS12 -keystore "$w/agent-trust.p12" -storepass changeit \
      -alias local-loopback -noprompt -file "$w/proxy.pem" >>"$logs/proxy-cert.log" 2>&1
    python3 "$p/packaged-sale-a2a-proxy.py" "$w" "$listingport" "$marketingport" >"$logs/a2a-proxy.log" 2>&1 & pids+=($!)
    for x in $(seq 1 60); do [[ ! -s "$w/marketing-tls-port" ]] || break; sleep .1; done
    listing_tls="$(cat "$w/listing-tls-port")"
    marketing_tls="$(cat "$w/marketing-tls-port")"
}

start_sale_redis() {
    local stage="$1" attempt
    local log="$logs/redis.log"
    if [[ "$stage" == cold ]]; then log="$logs/redis-cold.log"; fi
    env -i PATH="$PATH" LD_LIBRARY_PATH="${BK_SALE_REDIS_LIBRARY_PATH:-}" "$redis_bin" "$w/redis.conf" >"$log" 2>&1 & redis_pid=$!
    for attempt in $(seq 1 40); do
        kill -0 "$redis_pid" 2>/dev/null || return 1
        grep -Fq 'Ready to accept connections' "$log" && return 0
        sleep .1
    done
    return 1
}

boot_live_sale_agent_and_memory() {
    local promotion76_memory=
    local promotion76_memory_rpc=()
    local promotion76_agent_yaml=
    local promotion76_agent_args=()
    if [[ "${promotion76_native:-0}" == 1 ]]; then
        promotion76_wait_marketing_http
        promotion76_memory="      v2:
        authorization-context-enabled: true
        authz-authority-public-keys:
          auth-rehearsal: $(cat "$w/auth.pub")
        trusted-callers:
          agent-service:
            public-keys:
              agent-rehearsal: $(cat "$w/agent.pub")
            service-delivery: true
            allowed-agents-by-domain:
              supervisor: [supervisor-agent]"
        promotion76_memory_rpc=("-Dcom.bkanent.common.memory.MemoryV2RpcService=dubbo://[::1]:$memoryrpc/com.bkanent.common.memory.MemoryV2RpcService?serialization=fastjson2ctor&group=bkanent-memory&version=2.3.0")
        promotion76_agent_yaml='        capability-permissions:
          "[mcp:marketing-mcp-server:createMarketingContentDraft]": marketing.content.create.own
          "[mcp:marketing-mcp-server:getMarketingCampaignReceipt]": marketing.campaign.read
        mcp-target-audiences:
          marketing-mcp-server: marketing-content-service'
        promotion76_agent_args=(--spring.ai.model.chat=deepseek
          --spring.ai.mcp.client.enabled=true --spring.ai.mcp.client.type=SYNC --spring.ai.mcp.client.initialized=true
          "--spring.ai.mcp.client.streamable-http.connections.marketing-mcp-server.url=http://127.0.0.1:$marketingport"
          --spring.ai.mcp.client.streamable-http.connections.marketing-mcp-server.endpoint=/mcp)
        if [[ "${studio41_approval_binding:-0}" == 1 || "${studio54_pagination:-0}" == 1 ]]; then
            promotion76_agent_args+=(--agent.distributed.async-runtime.enabled=true)
        fi
    fi
    cat > "$w/memory.yml" <<YML
    memory:
$promotion76_memory
      system-constraint-bootstrap:
        enabled: false
      rag:
        versioned-authorization-required: true
        key-id: memory-local
        signing-secret: $memory_secret
        auth-key-id: principal-local
        auth-signing-secret: $principal_secret
    a2a:
      memory:
        key-id: memory-loopback
        private-key-file: $w/gateway.pem
YML
    mapfile -t unused < <(names A2aBeaconRpcService RagIndexRpcService RagRetrievalRpcService MemoryRagRetrievalRpcService)
    boot memory-service memory "$memorydb" "$memoryport" "$memoryrpc" "${unused[@]}" \
      "-Dcom.bkanent.common.rpc.AuthPermissionRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.rpc.AuthPermissionRpcService?serialization=fastjson2ctor" \
      "-Dcom.bkanent.common.rpc.RagPrincipalRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.rpc.RagPrincipalRpcService?serialization=fastjson2ctor"
    local store_witness_yaml=
    local store_witness_dubbo=() store_witness_profile=()
    if [[ "${store_save_witness_probe:-0}" == 1 ]]; then
        store_witness_yaml="    handoff:
      rehearsal:
        store-save-witness-enabled: true
        store-save-agent-private-key-file: $w/agent.pem"
        store_witness_dubbo=("-Dcom.bkanent.common.authz.HandoffStoreSaveWitnessRpc=dubbo://[::1]:$authrpc/com.bkanent.common.authz.HandoffStoreSaveWitnessRpc?serialization=fastjson2ctor&group=handoff-store-save-witness-v1&version=1.0")
        store_witness_profile=(--spring.profiles.active=handoff-rehearsal)
    fi
    cat > "$w/agent.yml" <<YML
$store_witness_yaml
    service:
      identity:
        key-id: agent-rehearsal
        private-key-file: $w/agent.pem
    agent:
      async-runtime:
        enabled: false
      authorization:
        enabled: true
        caller-service: agent-service
        key-id: agent-rehearsal
        private-key-path: $w/agent.pem
        public-key: $(cat "$w/agent.pub")
        audience: agent-service
        authority-public-keys:
          auth-rehearsal: $(cat "$w/auth.pub")
$promotion76_agent_yaml
        redis:
          protected-reader-configured: true
          host: 127.0.0.1
          port: $redisport
          username: agent-authz-reader
          password: $redis_reader
          tls: false
      memory:
        base-url: http://127.0.0.1:$memoryport
      memory-v2:
        key-id: agent-rehearsal
        private-key-file: $w/agent.pem
        base-url: http://127.0.0.1:$memoryport
      supervised-workflow:
        listing-uri: https://127.0.0.1:$listing_tls/a2a
        marketing-uri: https://127.0.0.1:$marketing_tls/a2a
      distributed:
        catalog:
          strict-nacos: false
        rate-limit:
            enabled: false
    a2a:
      auth:
        response-key-id: auth-rehearsal
        response-public-key: $(cat "$w/auth.pub")
      memory:
        key-id: agent-rehearsal
        private-key-file: $w/agent.pem
YML
    mapfile -t unused < <(names ListingMasterRpcService ListingBusinessSourceRpcService RagRetrievalRpcService RagSpaceAdminRpcService RagListingDomainRpcService MemoryRagRpcService)
    boot agent-service agent "$agentdb" "$agentport" "$agentrpc" "${unused[@]}" "${store_witness_dubbo[@]}" "${promotion76_memory_rpc[@]}" \
      "-Dcom.bkanent.common.rpc.AuthPermissionRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.rpc.AuthPermissionRpcService?serialization=fastjson2ctor" \
      "-Dcom.bkanent.common.authz.AuthAuthorizationRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.authz.AuthAuthorizationRpcService?serialization=fastjson2ctor" \
      "-Dcom.bkanent.common.rpc.A2aBeaconRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.rpc.A2aBeaconRpcService?serialization=fastjson2ctor" \
      "-Djavax.net.ssl.trustStore=$w/agent-trust.p12" -Djavax.net.ssl.trustStorePassword=changeit "${store_witness_profile[@]}" "${promotion76_agent_args[@]}" "$@"
}

prepare_live_sale_yaml() {
    local publication_operations=
    # 只有确实执行在售发布的隔离演习，才给 Agent 到 Marketing 的签名链授这两项。
    if [[ "$onsale_mq_probe" == 1 || "$same_house_mq_probe" == 1 ]]; then
        publication_operations=", marketing.campaign.prepare, marketing.campaign.publish"
    fi
    if [[ "${promotion76_native:-0}" == 1 ]]; then
        # 通用工作流绑定原人的完整签名操作集；补齐现有 Auth 服务模板已登记的挂牌操作。
        publication_operations=", listing.status.update.own, marketing.content.create.own, marketing.content.read.own, marketing.content.review.own, marketing.campaign.prepare, marketing.campaign.read, marketing.campaign.publish, marketing.channel.douyin.publish"
    fi
    cat > "$w/auth-redis.yaml" <<YML
    redis:
      enabled: true
      protected-writer-configured: true
      host: 127.0.0.1
      port: $redisport
      username: authz-writer
      password: $redis_writer
      tls: false
YML
    cat > "$w/auth-agent-trust.yaml" <<YML
      agent-rehearsal:
        service: agent-service
        public-key: $(cat "$w/agent.pub")
        operations: [BIND_EXECUTION, REFRESH_AUTHORIZATION]
        audiences: [agent-service]
        permission-codes: [listing.read, marketing.draft.write.own, marketing.draft.review.own$publication_operations]
YML
    cat > "$w/auth-a2a.yaml" <<YML
  a2a:
    response-key-id: auth-rehearsal
    response-private-key-file: $w/auth.pem
    trusted-identities:
      agent-rehearsal:
        caller-service: agent-service
        public-key: $(cat "$w/agent.pub")
        allowed-operations: [ISSUE_BEACON]
      listing-rehearsal:
        caller-service: listing-master-service
        public-key: $(cat "$w/listing.pub")
        allowed-operations: [RESOLVE_BEACON]
      marketing-rehearsal:
        caller-service: marketing-content-service
        public-key: $(cat "$w/marketing.pub")
        allowed-operations: [RESOLVE_BEACON]
  rag:
    rpc:
      trusted-keys:
        memory-local:
          caller-service: memory-service
          secret: $memory_secret
      response-key-id: principal-local
      response-secret: $principal_secret
YML
    cat > "$w/listing-a2a.yaml" <<YML
spring:
  ai:
    alibaba:
      a2a:
        server:
          enabled: true
          message-url: /a2a
          card:
            name: listing-agent
            url: https://127.0.0.1:$listing_tls/a2a
agent:
  a2a:
    authorization:
      enabled: true
      authority-public-keys:
        auth-rehearsal: $(cat "$w/auth.pub")
      trusted-caller-public-keys:
        agent-rehearsal: $(cat "$w/agent.pub")
YML
    cat > "$w/marketing-a2a.yaml" <<YML
spring:
  ai:
    alibaba:
      a2a:
        server:
          enabled: true
          message-url: /a2a
          card:
            name: marketing-agent
            url: https://127.0.0.1:$marketing_tls/a2a
agent:
  a2a:
    authorization:
      enabled: true
      authority-public-keys:
        auth-rehearsal: $(cat "$w/auth.pub")
      trusted-caller-public-keys:
        agent-rehearsal: $(cat "$w/agent.pub")
service:
  identity:
    key-id: marketing-rehearsal
    private-key-file: $w/marketing.pem
YML
}
