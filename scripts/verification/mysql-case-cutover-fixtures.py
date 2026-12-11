"""输出完全合成的迁移前/后营销台账；不连接任何服务。"""
import hashlib
import json
import sys


def sql(value):
    if value is None:
        return "NULL"
    if isinstance(value, int):
        return str(value)
    return "'" + value.replace("'", "''") + "'"


def insert(table, fields, values):
    print(f"INSERT INTO {table} ({','.join(fields.split())}) VALUES({','.join(map(sql, values))});")


phase = sys.argv[1]
assert phase in {"baseline", "upgraded"}
entries = [("old-post", "XIAOHONGSHU", "SUCCEEDED", "fixture-external-id", 1)] if phase == "baseline" else [
    ("mq-acked", "PUBLICATION_MQ", "ENQUEUED", None, 2),
    ("mq-unknown", "PUBLICATION_MQ", "OUTCOME_UNKNOWN", None, 3),
]
print("USE bk_marketing; START TRANSACTION;")
for label, platform, status, external, index in entries:
    task = f"mq-cutover-task-{label}"
    event = f"mq-cutover-command-{label}"
    run = f"mq-cutover-run-{label}"
    attempt = f"00000000-1111-4000-8000-00000000000{index}"
    receipt = f"00000000-2222-4000-8000-00000000000{index}"
    timeline = "2026-12-11 06:00:01.123456"
    insert("marketing_publication_workflow", "task_id actor_user_id department_id run_id session_id stage",
           [task, 77, 8, run, "mq-cutover-session", "DONE"])
    insert("marketing_publication_delivery_attempt",
           "attempt_id receipt_id task_id message_id actor_user_id department_id account_id binding_version platform "
           "plan_id plan_version snapshot_hash content_id content_revision content_hash status attempt_version lease_expires_at external_id recorded_at",
           [attempt, receipt, task, event, 77, 8, 7, 1, platform, "mq-cutover-plan", 1, "b"*64, "mwd-cutover-"+label,
            1, "a"*64, status, 3, timeline, external, timeline])
    command = dict(schemaVersion="1.0", contractVersion="1.0", sourceAgent="supervisor", targetAgent="marketing-agent",
                   sentAt="2026-12-11T06:00:00Z", action="marketing.publish.prepare", kind="RESUME_HUMAN",
                   messageId=event, workflowId=run, inReplyTo="mq-cutover-wait-"+label,
                   payload=dict(agentTaskId=task, challengeId="mq-cutover-challenge-"+label, approvalId="mq-cutover-approval-"+label,
                                decisionId="mq-cutover-decision-"+label, decision="PUBLISH", humanAction="marketing.confirm-publish",
                                subject=dict(resourceType="marketing-publication", resourceId="mq-cutover-plan", revision="1"),
                                answers={}))
    fingerprint = hashlib.sha256(json.dumps(command, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    unknown = status == "OUTCOME_UNKNOWN"
    if unknown:
        payload = dict(code="PUBLICATION_QUEUE_OUTCOME_UNKNOWN", message="Publication is not available for this request",
                       recovery="HUMAN_RECONCILIATION", diagnosticId=attempt)
    else:
        payload = dict(status=status, attemptId=attempt, receiptId=receipt, attemptVersion=3, recordedAt="2026-12-11T06:00:01Z",
                       plan=dict(planId="mq-cutover-plan", planVersion=1, snapshotHash="b"*64))
        payload["externalPublishId" if external else "queueMessageKey"] = external or attempt
    result = dict(schemaVersion="1.0", contractVersion="1.0", sourceAgent="marketing-agent", targetAgent="supervisor", kind="RESULT",
                  sentAt="2026-12-11T06:00:01Z", action="marketing.publish.prepare", messageId="mq-cutover-result-"+label,
                  inReplyTo=event, workflowId=run, status="FAILED" if unknown else "SUCCEEDED", payload=payload)
    insert("marketing_publication_workflow_receipt", "task_id message_id command_hash result_json",
           [task, event, fingerprint, json.dumps(result, separators=(",", ":"))])
print("COMMIT;")
