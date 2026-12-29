#!/usr/bin/env python3
"""独立退款五权、真实配置与隔离查询模拟守门。仅静态配置，不读密钥或目标数据。"""
from pathlib import Path
root=Path(__file__).resolve().parents[2]
read=lambda p:(root/p).read_text(encoding="utf-8")
env=read(".env.example");compose=read("docker-compose.yml");optional=read("docker-compose.commission-refund.yml")
auth=read("nacos/auth-service.yaml");listing=read("nacos/listing-master-service.yaml")
local=read("listing-master-service/src/main/resources/application.yml")
config=read("listing-master-service/src/main/java/com/bkanent/listing/service/ListingCommissionRefundVerificationConfiguration.java")
private="LISTING_COMMISSION_REFUND_AUTH_PRIVATE_KEY_FILE";public="LISTING_COMMISSION_REFUND_AUTH_PUBLIC_KEY";key="LISTING_COMMISSION_REFUND_AUTH_KEY_ID"
for k in (private,public,key,"LISTING_COMMISSION_REFUND_AUTH_HOST_PRIVATE_KEY_FILE"):assert k+"=" in env
assert f"{private}: ${{{private}:-}}" in compose and f"{public}: ${{{public}:-}}" in compose
assert f"{key}: ${{{key}:-listing-commission-refund-current}}" in compose
for t in (listing,local):
    assert f"auth-key-id: ${{{key}:listing-commission-refund-current}}" in t
    assert f"auth-private-key-file: ${{{private}:}}" in t
assert "source: ${LISTING_COMMISSION_REFUND_AUTH_HOST_PRIVATE_KEY_FILE:?" in optional
assert optional.count("read_only: true")==1 and optional.count("create_host_path: false")==1
assert optional.count("/run/secrets/listing-commission-refund.pem")==2
assert public not in optional and "target: /run/secrets/listing-commission-refund.pem" not in compose
acl="\n".join(auth.split("      listing-commission-refund-current:\n",1)[1].splitlines()[:5])
assert "service: listing-master-service" in acl and "audiences: [listing-master-service]" in acl
assert f"public-key: ${{{public}:}}" in acl
assert "operations: [CHECK_LISTING_COMMISSION_REFUND_SCOPE]" in acl
codes=acl.split("permission-codes: [",1)[1].split("]",1)[0].split(", ")
assert set(codes)=={"listing.commission.refund."+v for v in ("read.own","request.own","register.own","read.store","review.store")}
assert len(codes)==5 and "listing.commission.rate." not in acl and "listing.commission.issue." not in acl
assert '@Profile("refund-verification-rehearsal")' in config
assert 'name="listing.commission.refund.verification.isolated-enabled",havingValue="true"' in config
assert "HandoffIsolatedAdminSupport.requireLoopback(env)" in config
assert "refund-verification-rehearsal" not in compose and "verification.isolated-enabled" not in compose
assert "verification.isolated-enabled" not in local and "verification.isolated-enabled" not in listing
print("OK: 退款专用独立5权、可选只读密钥挂载、隔离显式模拟且正式不默认启用")
