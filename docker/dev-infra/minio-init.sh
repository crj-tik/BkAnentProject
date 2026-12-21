#!/bin/sh
set -eu
umask 077
fail() { printf '%s\n' "MinIO init refused: $1" >&2; exit 1; }
app=${CONFIGURED_APP_USER:-${MINIO_ACCESS_KEY:-}}
secret=${CONFIGURED_APP_SECRET:-${MINIO_SECRET_KEY:-}}
bucket=${MINIO_BUCKET:-generated-assets}
case "$bucket" in [a-z0-9]*[a-z0-9]) ;; *) fail 'invalid bucket';; esac
case "$bucket" in *[!a-z0-9.-]*|*..*) fail 'invalid bucket';; esac
[ "${#bucket}" -ge 3 ] && [ "${#bucket}" -le 63 ] || fail 'invalid bucket'
[ -n "$app" ] && [ "${#secret}" -ge 8 ] && [ "$app" != "${MINIO_ROOT_USER:?}" ] && [ "$secret" != "${MINIO_ROOT_PASSWORD:?}" ] || fail 'non-root application credentials required'
# 用户名要能原样用于签名输入与 IAM 回读；不截断、不转义重写现有身份。
case "$app" in -*|*[!a-zA-Z0-9_.@+-]*) fail 'unsupported application access key';; esac
# 换行不能通过 mc 的双行凭据输入；在写入 IAM 前拒绝，不截断。
nl='
'
case "$app$secret$MINIO_ROOT_USER$MINIO_ROOT_PASSWORD" in *"$nl"*) fail 'credentials contain newline';; esac
work=$(mktemp -d /tmp/minio-init.XXXXXX)
trap 'rm -rf "$work"' EXIT
export MC_CONFIG_DIR="$work/mc" MC_NO_COLOR=1 MC_DISABLE_PAGER=1
alias_set() {
    # mc 的 JSON alias 响应可能含凭据。指定签名版本避免以全局列桶来推断少权限用户是否有效。
    printf '%s\n%s\n' "$2" "$3" | mc alias set "$1" http://minio:9000 --api S3v4 --path on >/dev/null 2>&1 || fail 'alias setup'
}
alias_set root "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD"
alias_set application "$app" "$secret"
mc mb --ignore-existing "root/$bucket" >/dev/null 2>&1 || fail 'bucket initialization'
# 不能用只检查桶根的摘要替代完整匿名策略，也不覆盖已有策略。
anon=$(mc --json anonymous get-json "root/$bucket" 2>/dev/null) || fail 'bucket privacy lookup'
[ "$anon" = "{\"operation\":\"get-json\",\"status\":\"success\",\"bucket\":\"root/$bucket\",\"permission\":\"private\"}" ] || fail 'bucket is not private'

identity=$(printf '%s\n%s' "$bucket" "$app" | sha256sum | cut -c1-24)
policy="bk-media-png-$identity"
resource="arn:aws:s3:::$bucket"
# 单动作、单资源使回读比较不受服务端集合排序影响。两种 taskId 分别来自 submitTask 和 submitBatch。
uuid='????????-????-????-????-????????????'
{
    printf '%s' '{"Version":"2012-10-17","Statement":['
    printf '{"Effect":"Allow","Action":["s3:GetBucketLocation"],"Resource":["%s"]}' "$resource"
    # Java bucketExists 需要 HEAD；S3 的该检查与 ListBucket 共用权限，仅限这一个业务桶。
    printf ',{"Effect":"Allow","Action":["s3:ListBucket"],"Resource":["%s"]}' "$resource"
    for first in 1 2 3 4 5 6 7 8 9; do
        for task in '????????????????????????????????' "$uuid"; do
            for action in GetObject PutObject; do
                printf ',{"Effect":"Allow","Action":["s3:%s"],"Resource":["%s/%s*/%s/%s/v*.png"]}' "$action" "$resource" "$first" "$task" "$uuid"
            done
        done
    done
    printf ']}\n'
} >"$work/desired"
read_user() { mc --json admin user info root "$app" >"$work/user" 2>&1; }
verify_binding() {
    # 即使旧策略文本相同，也不将绑定于其他账户或组的共享策略当作本应用的私有策略。
    entities=$(mc --json admin policy entities root --policy "$policy" 2>/dev/null) || fail 'policy binding lookup'
    case "$entities" in
        *'"policyMappings":'*)
            user_map=",\"policyMappings\":[{\"policy\":\"$policy\",\"users\":[\"$app\"],\"groups\":null}]}}"
            case "$entities" in *"$user_map") ;; *) fail 'unexpected policy owners';; esac
            [ "$attached" = yes ] || fail 'unexpected user mapping';;
        *'"status":"success"'*'"timestamp":'*'}}') [ "$attached" = no ] || fail 'missing user mapping';;
        *) fail 'unknown policy mapping response';;
    esac
}
check_user() {
    # 不接管禁用账户、额外直接策略或组继承的权限。无法识别的响应也拒绝。
    info=$(tr -d '\r\n' <"$work/user")
    case "$info" in *'"userStatus":"enabled"'*) ;; *) fail 'user disabled or unknown status';; esac
    case "$info" in *'"memberOf":[]'*|*'"memberOf":null'*) ;; *'"memberOf":'*) fail 'group membership';; esac
    case "$info" in *'"policyName":"'"$policy"'"'*) attached=yes;; *'"policyName":""'*) attached=no;; *'"policyName":'*) fail 'unmanaged policy';; *) attached=no;; esac
}
if read_user; then
    existing=yes; check_user
    # 区分已签名但尚无权限与签名失败。无法确认旧密钥时绝不调用 user add 或 attach。
    code=$(curl --silent --noproxy '*' --max-time 8 --aws-sigv4 aws:amz:us-east-1:s3 --user "$app:$secret" -o "$work/auth" -w '%{http_code}' "http://minio:9000/$bucket?location") || fail 'user authentication unavailable'
    case "$code:$(tr -d '\r\n' <"$work/auth")" in 200:*LocationConstraint*|403:*'<Code>AccessDenied</Code>'*) ;; *) fail 'existing credentials did not authenticate';; esac
else
    case "$(tr -d '\r\n' <"$work/user")" in *'"Code":"XMinioAdminNoSuchUser"'*) existing=no; attached=no;; *) fail 'user lookup inconclusive';; esac
fi
read_policy() { mc --json admin policy info root "$policy" >"$work/result" 2>&1; }
if ! read_policy; then
    case "$(tr -d '\r\n' <"$work/result")" in *'"Code":"XMinioAdminNoSuchPolicy"'*) ;; *) fail 'policy lookup inconclusive';; esac
    mc admin policy create root "$policy" "$work/desired" >/dev/null 2>&1 || fail 'policy creation'
    read_policy || fail 'policy readback'
fi
actual=$(cat "$work/result")
case "$actual" in *'"Policy":'*) actual=${actual#*'"Policy":'};; *) fail 'missing policy document';; esac
case "$actual" in *',"CreateDate":'*) actual=${actual%',"CreateDate":'*};; *) actual=${actual%'},"isGroup":false}'};; esac
[ "$actual" = "$(cat "$work/desired")" ] || fail 'existing policy differs; not overwritten'
verify_binding
if [ "$existing" = no ]; then
    mc admin user add root "$app" "$secret" >/dev/null 2>&1 || fail 'user creation'
fi
if [ "$attached" = no ]; then
    mc admin policy attach root "$policy" --user "$app" >/dev/null 2>&1 || fail 'policy attachment'
fi
read_user || fail 'user readback'
check_user
[ "$attached" = yes ] || fail 'binding readback'
verify_binding
mc stat "application/$bucket" >/dev/null 2>&1 || fail 'application bucket HEAD'
printf '%s\n' 'MinIO application identity, scoped policy and private bucket verified.'
