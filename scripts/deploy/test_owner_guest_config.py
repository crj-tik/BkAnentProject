#!/usr/bin/env python3
"""验证外部访谈开关同源、默认关闭且不混入普通公共路由。"""
from pathlib import Path
import re
root=Path(__file__).resolve().parents[2]
env="INTERVIEW_OWNER_GUEST_ENABLED"
read=lambda p:(root/p).read_text(encoding="utf-8")
assert read(".env.example").count(env+"=false")==1
compose=read("docker-compose.yml")
assert compose.count(env+": ${"+env+":-false}")==2
for service in ("gateway", "interview-service"):
    block=re.split(r"(?m)^  [a-zA-Z0-9_-]+:\s*$",compose.split("\n  "+service+":\n",1)[1],maxsplit=1)[0]
    assert env+": ${"+env+":-false}" in block
for file in ("nacos/gateway.yaml","nacos/interview-service.yaml","gateway/src/main/resources/application.yml","interview-service/src/main/resources/application.yml"):
    assert "owner-guest-enabled: ${"+env+":false}" in read(file),file
gateway=read("nacos/gateway.yaml")
assert "id: interview-service\n            uri: lb://interview-service\n            predicates:\n              - Path=/interviews/**" in gateway
assert "public-routes:" not in gateway and "/interviews/external" not in gateway
assert "ownerGuestEnabled && !enabled" in read("gateway/src/main/java/com/bkanent/gateway/config/GatewayAuthorizationProperties.java")
assert "ownerGuestEnabled && !enabled" in read("interview-service/src/main/java/com/bkanent/interview/config/InterviewAuthorizationProperties.java")
print("SALES36_OWNER_GUEST_CONFIGURATION_DEFAULT_OFF_EXACT_EXISTING_ROUTE_OK")
