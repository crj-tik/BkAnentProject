# 只在本次独占迁移/合成管理人进行合法角色生命周期；不输出原头、签名、凭据或用户正文。
uvpc111_run() {
    [[ "$mode" == --authorization-lifecycle && "${BK_UVPC111_AUTHORIZATION_NATIVE:-0}" == 1 ]]
    local redis_cli="$(dirname "$redis_bin")/redis-cli"
    [[ -x "$redis_cli" ]]
    local javac_bin="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
    mkdir "$w/uvpc111-classes"
    "$javac_bin" -cp "$w/auth-lib/BOOT-INF/lib/*" -d "$w/uvpc111-classes" "$p/PackagedUvpc111Freshness.java"
    local -a verifier=(env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 BK_UVPC111_AUTHORIZATION_NATIVE=1
        "$java_bin" -cp "$w/uvpc111-classes:$w/auth-lib/BOOT-INF/lib/*" PackagedUvpc111Freshness)
    local -a probe=(python3 "$p/packaged-uvpc111-proof.py" "$w" "$gwport")
    # 本轮真实订阅仅收集事件编号/版本；不把通知内容或票据写日志。
    REDISCLI_AUTH="$redis_reader" LD_LIBRARY_PATH="${BK_SALE_REDIS_LIBRARY_PATH:-}" \
      python3 "$p/packaged-uvpc111-notify.py" "$w" "$redis_cli" "$redisport" >"$logs/uvpc111-notify.log" 2>&1 &
    children[uvpc111notify]=$!
    local until=$((SECONDS+12))
    until [[ -f "$w/uvpc111-notify-ready" ]];do
      kill -0 "${children[uvpc111notify]}" && ((SECONDS<until)) || return 1
      sleep .2
    done
    # 仅本轮固定身份、当前确切版本的合法只读接口；redis密码仅本次子进程环境。
    uvpc111_pair() {
        local actor="$1" rev="$2"
        [[ "$actor" =~ ^8700730[123]$ && "$rev" =~ ^[1-9][0-9]*$ ]]
        REDISCLI_AUTH="$redis_reader" LD_LIBRARY_PATH="${BK_SALE_REDIS_LIBRARY_PATH:-}" \
          "$redis_cli" -h 127.0.0.1 -p "$redisport" --user agent-authz-reader --raw GET "authz:{$actor}:head"
        # 已登记 writer 的合法同域读权限，仅取本次原版本，不执行任何Redis写入。
        REDISCLI_AUTH="$redis_writer" LD_LIBRARY_PATH="${BK_SALE_REDIS_LIBRARY_PATH:-}" \
          "$redis_cli" -h 127.0.0.1 -p "$redisport" --user authz-writer --raw GET "authz:{$actor}:snapshot:$rev"
    }
    uvpc111_version() {
        python3 - "$w/uvpc111-witness.json" "$1" "$2" <<'PY'
import json,sys
x=json.load(open(sys.argv[1]))[sys.argv[2]][sys.argv[3]]
assert isinstance(x,int) and x>0
print(x)
PY
    }
    uvpc111_check() {
        local actor="$1" rev="$2" policy="$3" end=$((SECONDS+28))
        until uvpc111_pair "$actor" "$rev" | "${verifier[@]}" live "$w/auth.pub" "$actor" "$rev" "$policy" 2>/dev/null;do
            ((SECONDS<end)) || { echo UVPC111_CURRENT_PUBLICATION_NOT_PROVEN;return 1;}
            sleep 1
        done
    }
    uvpc111_events() {
        local event n end=$((SECONDS+25))
        while read -r event n;do
          [[ "$event" =~ ^[0-9a-f-]{36}$ && "$n" =~ ^[12]$ ]]
          until [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_authorization_outbox WHERE event_id='$event' AND status='PUBLISHED' AND JSON_LENGTH(affected_users)=$n")" == 1 ]];do
            ((SECONDS<end)) || return 1;sleep 1
          done
        done < <(python3 -c 'import json,sys;[(print(e["id"],len(e["versions"]))) for e in json.load(open(sys.argv[1]))["events"]]' "$w/uvpc111-witness.json")
    }
    "${probe[@]}" initial
    uvpc111_check 87007301 "$(uvpc111_version initial manager)" full
    uvpc111_check 87007303 "$(uvpc111_version initial foreign)" full
    uvpc111_check 87007302 "$(uvpc111_version initial reader)" reader
    "${probe[@]}" narrow
    uvpc111_events
    uvpc111_check 87007301 "$(uvpc111_version narrow manager)" narrow
    uvpc111_check 87007303 "$(uvpc111_version narrow foreign)" narrow
    uvpc111_check 87007302 "$(uvpc111_version initial reader)" reader
    echo UVPC111_REAL_BATCH_ROLE_REVOKE_AND_ATOMIC_SIGNED_PUBLICATION_OK
    "${probe[@]}" parallel
    uvpc111_events
    uvpc111_check 87007301 "$(uvpc111_version parallel manager)" full
    uvpc111_check 87007303 "$(uvpc111_version parallel foreign)" full
    echo UVPC111_REAL_CONCURRENT_TWO_LEGITIMATE_MUTATIONS_MONOTONIC_VERSIONS_OK
    # 不通过API人工推进到期，不写数据库时钟；只从真实SQL观察调度器落账。
    local expected=$(( $(uvpc111_version parallel manager) + 1 )) end=$((SECONDS+95))
    until [[ "$(sale_mysql_root bk_auth -e "SELECT permission_revision FROM auth_user_authorization_state WHERE user_id=87007301")" == "$expected" ]];do
        ((SECONDS<end)) || { echo UVPC111_NATURAL_GRANT_BOUNDARY_NOT_PROVEN;return 1; }
        sleep 1
    done
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_authorization_outbox WHERE reason='GRANT_BOUNDARY' AND JSON_CONTAINS(affected_users,'87007301')")" == 1 ]]
    "${probe[@]}" expired
    uvpc111_check 87007301 "$expected" empty
    echo UVPC111_REAL_NATURAL_EXPIRY_ONE_REVISION_AND_NO_OLD_ROLE_PERMISSION_OK
    "${probe[@]}" restore
    uvpc111_events
    local restored="$(uvpc111_version restored manager)"
    uvpc111_check 87007301 "$restored" full
    uvpc111_check 87007303 "$(uvpc111_version restored foreign)" full
    # 真实订阅必须见过每笔已确认的原事件，允许合法重传但每个版本/受影响人事实不丢。
    python3 - "$w/uvpc111-witness.json" "$logs/uvpc111-notify.log" <<'PY'
import sys,json,time
witness=json.load(open(sys.argv[1]))
events=witness["events"]
assert len(events)==4
# 发布器按发送时的最新权威版本重建，而非通知旧 outbox 版本。
# 只有本轮两笔并发写共享的同一人可使用它们已由真实 API 核对的后版本。
expected={}
for i,event in enumerate(events):
    for uid,rev in event["versions"].items():
        allowed={str(rev)}
        if i in (1,2):
            allowed.update(str(other["versions"][uid]) for other in events[1:3]
                           if uid in other["versions"] and other["versions"][uid]>=rev)
        expected[event["id"],uid]=allowed
end=time.monotonic()+12
while True:
    observed={tuple(x.split()[1:]) for x in open(sys.argv[2]) if x.startswith("UVPC111_NOTIFY ")}
    actual={(event,uid) for event,uid,rev in observed
            if rev in expected.get((event,uid),())}
    relevant_ids={event["id"] for event in events}
    assert all((event,uid) in expected and rev in expected[event,uid]
               for event,uid,rev in observed if event in relevant_ids),"真实通知受影响人或版本不匹配"
    if expected.keys()<=actual:break
    assert time.monotonic()<end,f"真实通知尚未对账: 缺少 {len(expected.keys()-actual)} 项"
    time.sleep(.25)
print("UVPC111_REAL_NORMAL_PUBLICATION_NOTICES_AND_OUTBOX_MATCH_OK")
PY
    # 捕获的真实签名对象只驻本测试JVM内，停止本轮 Auth 让原权威窗口真实流逝。
    (uvpc111_pair 87007301 "$restored" | "${verifier[@]}" hold "$w/auth.pub" 87007301 "$restored" full) >"$logs/uvpc111-held-head.log" 2>&1 &
    children[uvpc111hold]=$!
    end=$((SECONDS+15))
    until grep -Fxq UVPC111_REAL_SIGNED_HEAD_SNAPSHOT_VERSION_OK "$logs/uvpc111-held-head.log";do
      kill -0 "${children[uvpc111hold]}" && ((SECONDS<end)) || return 1;sleep .2
    done
    stop_one gateway
    stop_one auth
    wait "${children[uvpc111hold]}"
    unset 'children[uvpc111hold]'
    grep -Fxq UVPC111_REAL_ORIGINAL_SIGNED_FRESHNESS_NATURALLY_EXPIRED "$logs/uvpc111-held-head.log"
    end=$((SECONDS+35))
    until [[ -z "$(REDISCLI_AUTH="$redis_reader" LD_LIBRARY_PATH="${BK_SALE_REDIS_LIBRARY_PATH:-}" "$redis_cli" -h 127.0.0.1 -p "$redisport" --user agent-authz-reader --raw GET 'authz:{87007301}:head')" ]];do
       ((SECONDS<end)) || return 1;sleep 1
    done
    echo UVPC111_REAL_AUTH_STOP_SIGNED_HEAD_EXPIRES_NO_CACHE_RENEWAL_OK
    # 同一已封制品/同一已受管数据及Redis，先恢复真实发布器，未发任何新的用户请求前观察存续活跃索引重建。
    boot auth auth-service "$authport" "$authrpc" uvpc111-restored "--spring.profiles.active=local" "--spring.datasource.url=$db" \
      --dubbo.protocol.serialization=fastjson2ctor --dubbo.protocol.prefer-serialization=fastjson2ctor \
      "--spring.config.additional-location=file:$w/auth.yml,file:$w/auth-db.yaml"
    wait_http auth "$authport" /auth/health
    wait_auth_rpc
    uvpc111_check 87007301 "$restored" full
    uvpc111_check 87007303 "$(uvpc111_version restored foreign)" full
    boot gateway gateway "$gwport" "$gwrpc" uvpc111-restored "${auth_rpc_args[@]}" "--spring.config.location=file:$w/gateway.yml"
    wait_http gateway "$gwport" /auth/health
    "${probe[@]}" final
    uvpc111_events
    echo UVPC111_REAL_AUTH_RESTART_SHARED_ACTIVE_REBUILD_ORIGINAL_VERSION_AND_SCOPE_OK
}
