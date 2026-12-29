-- 仅 r01 工作台当前容器地址。只读权限覆盖实际 Mapper 的签约排除子查询。
-- 执行器先核对专用账号不存在，创建后在锁定状态核验权限，通过后才解锁。
CREATE USER 'r01_t05_listing_ro'@'{{HOST}}' IDENTIFIED BY '{{PASSWORD}}'
    REQUIRE SSL WITH MAX_USER_CONNECTIONS 2 ACCOUNT LOCK;
GRANT SELECT ON bk_listing.listing_info TO 'r01_t05_listing_ro'@'{{HOST}}';
GRANT SELECT ON bk_listing.listing_rag_revision TO 'r01_t05_listing_ro'@'{{HOST}}';
GRANT SELECT ON bk_listing.listing_signing_primary_hold TO 'r01_t05_listing_ro'@'{{HOST}}';
GRANT SELECT ON bk_listing.listing_signing_registration TO 'r01_t05_listing_ro'@'{{HOST}}';
GRANT SELECT ON bk_listing.listing_signing_draft TO 'r01_t05_listing_ro'@'{{HOST}}';
