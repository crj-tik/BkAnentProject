#!/usr/bin/env bash
# 使用已启动的隔离 RocketMQ 和已建的一队列测试主题，复跑签名发布及同消息读回。
set -euo pipefail
cd "$(dirname "$0")/../.."
namesrv="${PUBLICATION_MQ_TEST_NAMESRV:-127.0.0.1:19876}"
topic="${PUBLICATION_MQ_TEST_TOPIC:?请指定隔离测试主题}"
[[ "$namesrv" =~ ^127\.0\.0\.1:[0-9]{4,5}$ && "$topic" =~ ^bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}$ ]] || exit 64
id="mq-$(date +%s)-$$"
artifact="marketing-content-service/target/local-draft-$id.classpath"
if [ -e "$artifact" ]; then exit 65; fi
trap 'rm -f -- "$artifact"' EXIT
mvn="${MAVEN_BIN:-mvn}"
tests=DepartmentPublicationWorkflowTest,DepartmentPublicationDeliveryLedgerTest,A2aWorkflowContractTest,LocalDraftProviderClasspathTest
labels=()
if [[ -n "${PUBLICATION_MQ_LABEL_TEST_TOPIC:-}" ]]; then
    [[ "$PUBLICATION_MQ_LABEL_TEST_TOPIC" =~ ^bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}$ && "$PUBLICATION_MQ_LABEL_TEST_TOPIC" != "$topic" ]] || exit 64
    tests+=',MarketingDraftWorkflowTest#mcpReceivesTheSameTwoDistinctLabeledImagesShownForReviewInOrder'
    labels=(-DpublicationMqLabelRehearsal=true "-DpublicationMqLabelTopic=$PUBLICATION_MQ_LABEL_TEST_TOPIC")
fi
"$mvn" -B -ntp "$@" -pl marketing-content-service -am test \
    "-Dtest=$tests" "${labels[@]}" \
    -Dsurefire.failIfNoSpecifiedTests=false "-DlocalDraftRehearsalId=$id" \
    -DpublicationMqRehearsal=true "-DpublicationMqTestNamesrv=$namesrv" "-DpublicationMqTestTopic=$topic"
"$mvn" -B -ntp "$@" -pl agent-service -am test \
    -Dtest=SupervisedPublicationLocalRehearsalTest,SupervisedPublicationCoordinatorTest,SupervisedPublicationResendTest,SupervisedPublicationHttpBoundaryTest \
    -Dsurefire.failIfNoSpecifiedTests=false "-DlocalPublicationRehearsalId=$id" \
    "-DlocalPublicationMqTestTopic=$topic" "-DpublicationMqTestNamesrv=$namesrv"
