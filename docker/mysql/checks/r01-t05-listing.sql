-- 与迁移共用临时源行，文本逐字节比较，数值按业务精度比较。
SELECT COUNT(*)=120 AND SUM(l.deleted)=10
FROM t05_rows t JOIN listing_info l ON l.id=t.id
JOIN listing_rag_revision r ON r.listing_id=t.id
WHERE l.deleted=t.gone AND r.tombstone=t.gone AND r.revision=t.rev
  AND r.content_hash=BINARY t.digest AND r.latest_event_id=BINARY t.event_key
  AND l.area=t.area AND l.total_price=t.total_price
  AND l.title=BINARY t.title AND l.address=BINARY t.address AND l.status=BINARY t.status
  AND l.layout=BINARY t.layout AND (l.floor_level <=> BINARY t.floor_level)
  AND (l.decoration <=> BINARY t.decoration) AND (l.school_zone <=> BINARY t.school_zone)
  AND (l.traffic <=> BINARY t.traffic) AND (l.description <=> BINARY t.description)
  AND l.verification_status=BINARY t.verification_status AND l.ocr_status=BINARY 'PENDING'
  AND l.image_urls IS NULL AND l.floor_plan_urls IS NULL AND l.video_urls IS NULL;
