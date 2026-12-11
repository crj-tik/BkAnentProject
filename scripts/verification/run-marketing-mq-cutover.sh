#!/usr/bin/env bash
# 仅使用临时 H2 文件和本机应用进程；不连接目标数据库、消息队列或外部渠道。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
baseline=decd95759fc440807716d710626f7c105e17155a
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
git archive "$baseline" | tar -x -C "$work"
mvn="${MAVEN_BIN:-mvn}"
settings="${MAVEN_SETTINGS:-.mvn-settings.xml}"
jar=marketing-content-service/target/marketing-content-service-1.0.0-SNAPSHOT.jar
unset BK_ROLLBACK_MYSQL_HOST BK_ROLLBACK_MYSQL_SECRET
(cd "$work"; "$mvn" -B -ntp -s "$settings" "$@" -pl marketing-content-service -am -Dmaven.test.skip=true package)
"$mvn" -B -ntp -s "$settings" "$@" -pl marketing-content-service -am -Dmaven.test.skip=true package
"$mvn" -B -ntp -s "$settings" "$@" -pl marketing-content-service -am test \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest=PackagedMarketingRollbackTest -DrollbackMqReceiptsProbe=true \
    "-DrollbackLegacyMarketingJar=$work/$jar" "-DrollbackCurrentMarketingJar=$root/$jar" | tee "$work/rehearsal.log"
grep -Fxq 'PACKAGED_MQ_RECEIPTS_ROLLBACK_OK' "$work/rehearsal.log"
