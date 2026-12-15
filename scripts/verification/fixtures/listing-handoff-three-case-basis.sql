SET @h=UNHEX(REPEAT('11',32)); SET @d=REPEAT('11',32); SET @r=UNHEX(REPEAT('22',32));
INSERT INTO listing_info(id,broker_id,title,address,layout,area,total_price,status,owner_user_id,owner_customer_id,version)
VALUES (91101,41,'fixture','fixture','fixture',90,1000,'ON_SALE',123,12,5),
       (91102,41,'fixture','fixture','fixture',90,1000,'ON_SALE',123,12,5),
       (91103,41,'fixture','fixture','fixture',90,1000,'ON_SALE',123,12,5);
INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
VALUES ('draft-open',91101,5,11,12,123,41,'draft-open-cmd',1),
       ('draft-registered',91102,5,11,12,123,41,'draft-registered-cmd',1),
       ('draft-transfer',91103,5,11,12,123,41,'draft-transfer-cmd',1);
INSERT INTO listing_signing_draft_day_store_origin VALUES
       ('draft-open',91101,5,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'draft-open-cmd',@d,@d,@d,8),
       ('draft-registered',91102,5,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'draft-registered-cmd',@d,@d,@d,8);
INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision,registered_company_id)
VALUES ('sign-correct','draft-registered','hold-sign',123,'sign-command',@h,1,1000,'fixture','buyer',1,'seller',1,2,'CORRECTION_REQUIRED',2,101),
       ('sign-approved','draft-transfer','hold-transfer',123,'sign-approved-command',@h,1,1000,'fixture','buyer',1,'seller',1,2,'APPROVED',2,101);
INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms)
VALUES (91102,'hold-sign','sign-correct',2),(91103,'hold-transfer','sign-approved',2);
INSERT INTO listing_signing_revision(signing_id,revision_after,event_id,listing_id,hold_id,actor_user_id,action,request_id,request_hash,reason,recorded_ms)
VALUES ('sign-correct',2,'sign-return',91102,'hold-sign',124,'RETURN','sign-return-cmd',@r,'fixture',4);
INSERT INTO listing_signing_single_submission_day_store_origin VALUES
       ('sign-correct','draft-registered','hold-sign',91102,5,@d,@d,@d,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'sign-command',@d,@d,@d,8);
INSERT INTO listing_signing_approval VALUES
       ('approval',91103,'sign-approved','hold-transfer',124,'sign-approval-cmd',@r,1,2,1,5,@h,'fixture',4);
INSERT INTO listing_transfer_submission VALUES
       ('transfer-material',91103,'sign-approved','approval','hold-transfer',2,1,123,41,'transfer-submit-cmd',@r,@h,5,'fixture','fixture',6);
INSERT INTO listing_transfer_return VALUES
       ('transfer-return',91103,'sign-approved','transfer-material',1,125,'transfer-return-cmd',@r,'fixture',7);
INSERT INTO listing_transfer_first_day_store_origin VALUES
       ('transfer-material',91103,'sign-approved','approval','hold-transfer',2,1,@d,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'transfer-submit-cmd',@d,@d,@d,8);
