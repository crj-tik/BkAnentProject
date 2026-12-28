#!/usr/bin/env python3
"""精确核对费率专用环境接线与作用域；不读取、生成或使用真实凭据。"""
from pathlib import Path

root = Path(__file__).resolve().parents[2]
read = lambda p: (root / p).read_text(encoding="utf-8")
env = read(".env.example")
compose = read("docker-compose.yml")
optional = read("docker-compose.commission-rate.yml")
auth = read("nacos/auth-service.yaml")
listing = read("nacos/listing-master-service.yaml")
local = read("listing-master-service/src/main/resources/application.yml")
private = "LISTING_COMMISSION_RATE_AUTH_PRIVATE_KEY_FILE"
public = "LISTING_COMMISSION_RATE_AUTH_PUBLIC_KEY"
key_id = "LISTING_COMMISSION_RATE_AUTH_KEY_ID"
for k in (private, public, key_id, "LISTING_COMMISSION_RATE_AUTH_HOST_PRIVATE_KEY_FILE"):
    assert k+"=" in env
assert f"{private}: ${{{private}:-}}" in compose
assert f"{public}: ${{{public}:-}}" in compose
assert f"{key_id}: ${{{key_id}:-listing-commission-rate-current}}" in compose
for text in (listing, local):
    assert f"auth-key-id: ${{{key_id}:listing-commission-rate-current}}" in text
    assert f"auth-private-key-file: ${{{private}:}}" in text
    assert "freeze-enabled: ${LISTING_COMMISSION_FREEZE_ENABLED:false}" in text
assert "source: ${LISTING_COMMISSION_RATE_AUTH_HOST_PRIVATE_KEY_FILE:?" in optional
assert optional.count("read_only: true")==1 and optional.count("create_host_path: false")==1
assert optional.count("/run/secrets/listing-commission-rate.pem")==2
assert public not in optional and "LISTING_COMMISSION_FREEZE_ENABLED" not in optional
assert "target: /run/secrets/listing-commission-rate.pem" not in compose
acl = auth.split("      listing-commission-rate-current:\n", 1)[1].split("      listing-commission-review-current:\n", 1)[0]
assert "service: listing-master-service" in acl and "audiences: [listing-master-service]" in acl
assert f"public-key: ${{{public}:}}" in acl
assert "operations: [CHECK_LISTING_COMMISSION_RATE_STORE]" in acl
codes = acl.split("permission-codes: [",1)[1].split("]",1)[0].split(", ")
assert set(codes)=={
 "listing.commission.rate.read.own","listing.commission.rate.request.own",
 "listing.commission.rate.read.store","listing.commission.rate.review.store",
 "listing.commission.rate.read.supervisor","listing.commission.rate.review.supervisor",
 "listing.signing.write.own","listing.signing.collaboration.registration.write.own"}
assert len(codes)==8
assert "auth.commission.rate.supervisor" not in acl
print("OK: exact fee-rate service ACL and opt-in read-only private-key mount; no credential or freeze default")
