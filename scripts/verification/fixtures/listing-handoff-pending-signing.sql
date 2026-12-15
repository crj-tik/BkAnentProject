-- 四个互不复用的原待审材料：首次单/双、被退回后单/双重提。
SET @first=UNHEX(REPEAT('11',32)); SET @firstHex=REPEAT('11',32);
SET @returned=UNHEX(REPEAT('22',32)); SET @returnHex=REPEAT('22',32);
SET @revised=UNHEX(REPEAT('33',32)); SET @revisedHex=REPEAT('33',32);
SET @proposal=REPEAT('44',32);
INSERT INTO listing_info(id,broker_id,title,address,layout,area,total_price,status,owner_user_id,owner_customer_id,version)
VALUES (91104,41,'合成','合成','合成',90,1000,'ON_SALE',123,12,5),
       (91105,41,'合成','合成','合成',90,1000,'ON_SALE',123,12,5),
       (91106,41,'合成','合成','合成',90,1000,'ON_SALE',123,12,5),
       (91107,41,'合成','合成','合成',90,1000,'ON_SALE',123,12,5);
INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
VALUES ('draft-si',91104,5,11,12,123,41,'d-si',1),('draft-di',91105,5,11,12,123,41,'d-di',1),
       ('draft-sr',91106,5,11,12,123,41,'d-sr',1),('draft-dr',91107,5,11,12,123,41,'d-dr',1);
INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision,registered_company_id)
VALUES ('pending-si','draft-si','hold-si',123,'orig-si',@first,1,1000,'合成','b',1,'s',1,20,'PENDING_REVIEW',1,101),
       ('pending-di','draft-di','hold-di',123,'orig-di',@first,1,1000,'合成','b',1,'s',1,20,'PENDING_REVIEW',1,101),
       ('pending-sr','draft-sr','hold-sr',123,'orig-sr',@first,1,1000,'合成','b',1,'s',1,20,'PENDING_REVIEW',3,101),
       ('pending-dr','draft-dr','hold-dr',123,'orig-dr',@first,1,1000,'合成','b',1,'s',1,20,'PENDING_REVIEW',3,101);
INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms)
VALUES (91104,'hold-si','pending-si',20),(91105,'hold-di','pending-di',20),(91106,'hold-sr','pending-sr',20),(91107,'hold-dr','pending-dr',20);
INSERT INTO listing_signing_single_submission_day_store_origin VALUES
 ('pending-si','draft-si','hold-si',91104,5,@firstHex,@firstHex,@firstHex,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'orig-si',@firstHex,@firstHex,@firstHex,8);
INSERT INTO listing_signing_collaboration VALUES
 ('collab-di',91105,5,12,123,128,41,48,101,'invite-di',1,100),('collab-dr',91107,5,12,123,128,41,48,101,'invite-dr',1,100);
INSERT INTO listing_signing_collaboration_registration VALUES ('collab-di','pending-di',1),('collab-dr','pending-dr',1);
INSERT INTO listing_signing_buyer_confirmation VALUES ('collab-di',1,128,11,'b',1,'buy-di',10),('collab-dr',1,128,11,'b',1,'buy-dr',10);
INSERT INTO listing_signing_seller_confirmation VALUES ('collab-di',1,123,12,'s',1,'sell-di',11),('collab-dr',1,123,12,'s',1,'sell-dr',11);
INSERT INTO listing_signing_collab_registration_day_store_origin VALUES
 ('pending-di','draft-di','hold-di','collab-di',1,91105,5,@firstHex,@firstHex,@firstHex,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'orig-di',@firstHex,@firstHex,@firstHex,8);
INSERT INTO listing_signing_revision(signing_id,revision_after,event_id,listing_id,hold_id,actor_user_id,action,request_id,request_hash,reason,recorded_ms,listing_version)
VALUES ('pending-sr',2,'return-sr',91106,'hold-sr',125,'RETURN','rev-ret-sr',@returned,'合成',30,NULL),
       ('pending-dr',2,'return-dr',91107,'hold-dr',125,'RETURN','rev-ret-dr',@returned,'合成',30,NULL),
       ('pending-sr',3,'resub-sr',91106,'hold-sr',123,'RESUBMIT','rev-new-sr',@revised,'合成',50,5),
       ('pending-dr',3,'resub-dr',91107,'hold-dr',123,'RESUBMIT','rev-new-dr',@revised,'合成',50,5);
INSERT INTO listing_signing_collaboration_correction VALUES
 ('proposal-dr','pending-dr',2,1,'hold-dr','return-dr',123,'proposal-create',@first,1,1000,'合成','合成',35);
INSERT INTO listing_signing_collaboration_correction_confirm VALUES
 ('proposal-dr','BUYER',128,'reconfirm-b',@proposal,11,'b',1,40),('proposal-dr','SELLER',123,'reconfirm-s',@proposal,12,'s',1,41);
INSERT INTO listing_signing_single_resubmission_day_store_origin VALUES
 ('pending-sr',3,'resub-sr','hold-sr',91106,5,'return-sr',2,@returnHex,1,5,@firstHex,@revisedHex,@firstHex,
  '2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'rev-new-sr',@firstHex,@firstHex,@firstHex,8);
INSERT INTO listing_signing_collab_resubmission_day_store_origin VALUES
 ('pending-dr',3,'resub-dr','hold-dr',91107,5,'collab-dr','proposal-dr',1,@proposal,'return-dr',2,@returnHex,1,5,@firstHex,@revisedHex,@firstHex,
  '2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'rev-new-dr',@firstHex,@firstHex,@firstHex,8);
