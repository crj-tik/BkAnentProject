-- 原 STORE 首次图文送审保存冻结 v2 的确切原审；v1 和旧记录不变。
ALTER TABLE marketing_hr_workflow_review_origin
  DROP CHECK marketing_hr_workflow_review_origin_chk_1,
  ADD CONSTRAINT ck_hr_workflow_review_identity_edition
    CHECK(original_actor>0 AND company_id>0 AND original_store>0 AND original_broker>0
          AND (revision_no=1 OR (revision_no=2 AND step_kind='OPEN')));
