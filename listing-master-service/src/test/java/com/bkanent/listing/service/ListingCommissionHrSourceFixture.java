package com.bkanent.listing.service;

import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

/** 真实冻结、实际办结生成双侧账；审批原始来源使用合成行，不访问外部人事或真实个人资料。 */
final class ListingCommissionHrSourceFixture {
    private static String id(){return UUID.randomUUID().toString();}
    record Seed(String signing,String completion,String draft,String collaboration,UUID buyer,UUID seller){}
    static void schema(JdbcTemplate j){
        for(String ddl:List.of(
          "listing_info(id BIGINT PRIMARY KEY,version BIGINT,deleted INT,owner_user_id BIGINT,broker_id BIGINT)",
          "listing_signing_draft(draft_id CHAR(36) PRIMARY KEY,listing_id BIGINT,listing_version BIGINT,actor_user_id BIGINT,broker_id BIGINT)",
          "listing_signing_registration(signing_id CHAR(36) PRIMARY KEY,initial_hold_id CHAR(36),draft_id CHAR(36),registered_company_id BIGINT,status VARCHAR(20),registration_revision BIGINT,actor_user_id BIGINT,declared_price_yuan DECIMAL(16,2),request_hash BINARY(32),request_id VARCHAR(64) DEFAULT 'synthetic-formal-confirm')",
          "listing_signing_approval(approval_id CHAR(36),hold_id CHAR(36),signing_id CHAR(36),listing_id BIGINT,revision_after BIGINT,actor_user_id BIGINT,facts_revision BIGINT,approved_ms BIGINT)",
          "listing_signing_primary_hold(listing_id BIGINT,signing_id CHAR(36),hold_id CHAR(36))",
          "listing_signing_revision(event_id CHAR(36),actor_user_id BIGINT,signing_id CHAR(36),listing_id BIGINT,hold_id CHAR(36),revision_after BIGINT,action VARCHAR(20),declared_price_yuan DECIMAL(16,2),request_hash BINARY(32))",
          "listing_signing_collaboration_registration(signing_id CHAR(36),collaboration_id CHAR(36))",
          "listing_signing_collaboration(collaboration_id CHAR(36),seller_user_id BIGINT,buyer_user_id BIGINT)",
          "listing_transfer_completion(completion_id CHAR(36) PRIMARY KEY,listing_id BIGINT,signing_id CHAR(36),submission_id CHAR(36),approval_id CHAR(36),hold_id CHAR(36),signing_revision BIGINT,evidence_revision BIGINT,actor_user_id BIGINT,content_digest BINARY(32),transferred_ms BIGINT,confirmed_ms BIGINT)",
          "listing_transfer_submission(submission_id CHAR(36),listing_id BIGINT,signing_id CHAR(36),approval_id CHAR(36),hold_id CHAR(36),signing_revision BIGINT,evidence_revision BIGINT,actor_user_id BIGINT,content_digest BINARY(32),reported_transfer_ms BIGINT,submitted_ms BIGINT)",
          "listing_transfer_return(submission_id CHAR(36),signing_id CHAR(36),evidence_revision BIGINT,actor_user_id BIGINT)",
          "listing_transfer_termination(signing_id CHAR(36))","listing_signing_cancellation(signing_id CHAR(36))",
          "listing_application(application_id CHAR(36),actor_user_id BIGINT,submitted_owner_user_id BIGINT)",
          "listing_viewing_appointment(appointment_id CHAR(36),actor_user_id BIGINT)","listing_temporary_viewing_appointment(appointment_id CHAR(36),actor_user_id BIGINT)",
          "listing_hr_collaboration_registration_buyer(signing_id CHAR(36),actual_buyer BIGINT)",
          "listing_hr_application_origin(actor_user_id BIGINT,original_store BIGINT,application_id CHAR(36))",
          "listing_hr_collaboration_side(actor_user_id BIGINT,original_store BIGINT,collaboration_id CHAR(36))"
        ))j.execute("CREATE TABLE "+ddl);
        j.execute("CREATE TABLE listing_hr_returned_signing_handler(signing_id CHAR(36) PRIMARY KEY,listing_id BIGINT,case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64),source_digest CHAR(64),company_id BIGINT,original_store BIGINT,original_actor BIGINT,original_broker BIGINT,next_actor BIGINT,next_broker BIGINT,prepared_id CHAR(64),effect_id CHAR(64))");
        j.execute("CREATE TABLE listing_hr_returned_signing_continuation(event_id CHAR(36),signing_id CHAR(36),case_ref CHAR(36),version_no BIGINT,effect_id CHAR(64),actual_actor BIGINT,actual_broker BIGINT)");
        j.execute("CREATE TABLE listing_hr_signing_followup(signing_id CHAR(36) PRIMARY KEY,listing_id BIGINT,case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64),source_digest CHAR(64),company_id BIGINT,original_store BIGINT,original_actor BIGINT,next_actor BIGINT,next_broker BIGINT,prepared_id CHAR(64),effect_id CHAR(64))");
        j.execute("CREATE TABLE listing_hr_transfer_handler(signing_id CHAR(36) PRIMARY KEY,listing_id BIGINT,case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64),source_digest CHAR(64),company_id BIGINT,original_store_id BIGINT,original_actor BIGINT,original_broker BIGINT,next_actor BIGINT,next_broker BIGINT,prepared_id CHAR(64),effect_id CHAR(64),approval_id CHAR(36),hold_id CHAR(36),registration_revision BIGINT,return_id CHAR(36),prior_submission_id CHAR(36),prior_evidence_revision BIGINT,prior_material_digest CHAR(64))");
        j.execute("CREATE TABLE listing_hr_unsigned_signing_handler(draft_id CHAR(36) PRIMARY KEY,listing_id BIGINT,case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64),source_digest CHAR(64),company_id BIGINT,original_store BIGINT,original_actor BIGINT,original_broker BIGINT,next_actor BIGINT,next_broker BIGINT,prepared_id CHAR(64),effect_id CHAR(64))");
        j.execute("CREATE TABLE listing_hr_unsigned_signing_submission(signing_id CHAR(36) PRIMARY KEY,draft_id CHAR(36),listing_id BIGINT,initial_hold_id CHAR(36),case_ref CHAR(36),version_no BIGINT,effect_id CHAR(64),original_actor BIGINT,original_broker BIGINT,actual_actor BIGINT,actual_broker BIGINT,company_id BIGINT,original_store BIGINT,receipt_digest CHAR(64))");
        j.execute("CREATE TABLE listing_signing_single_submission_day_store_origin(signing_id CHAR(36),draft_id CHAR(36),hold_id CHAR(36),listing_id BIGINT,actor_user_id BIGINT,broker_id BIGINT,company_id BIGINT,current_store_org_id BIGINT,receipt_digest CHAR(64),command_id VARCHAR(64),verified_at_epoch BIGINT)");
        for(String t:List.of("appointment_handler","temporary_appointment_handler","collaboration_buyer_handler"))
            j.execute("CREATE TABLE listing_hr_"+t+"(next_actor BIGINT)");
    }
    record DealKeys(String signing,String hold,String approval,String completion,String draft){}
    static Seed generate(JdbcTemplate j){return generate(j,true,null,k->{});}
    static Seed generate(JdbcTemplate j,boolean dual,ListingCommissionAuthority bridge,java.util.function.Consumer<DealKeys> prepare){
        var signing=id();var hold=id();var approval=id();var submitted=id();var done=id();var collaboration=id();var draft=id();
        byte[] declaration=new byte[32];java.util.Arrays.fill(declaration,(byte)32);
        var db=new DataSourceTransactionManager(Objects.requireNonNull(j.getDataSource()));var tx=new TransactionTemplate(db);
        var terms=new ListingCommissionTerms(j);ReflectionTestUtils.setField(terms,"freezeEnabled",true);
        var beans=new StaticListableBeanFactory();if(bridge!=null)beans.addBean("actual",bridge);
        var provider=beans.getBeanProvider(ListingCommissionAuthority.class);
        var charge=new ListingCommissionService(j,db,terms,provider,new StaticListableBeanFactory().getBeanProvider(ListingCommissionManagerAuthority.class));
        String[] tables={"listing_info(id,version,deleted,owner_user_id,broker_id)","listing_signing_draft(draft_id,listing_id,listing_version,actor_user_id,broker_id)","listing_signing_registration(signing_id,initial_hold_id,draft_id,registered_company_id,status,registration_revision,actor_user_id,declared_price_yuan,request_hash)","listing_signing_approval(approval_id,hold_id,signing_id,listing_id,revision_after,actor_user_id,facts_revision,approved_ms)","listing_signing_primary_hold(listing_id,signing_id,hold_id)","listing_signing_collaboration_registration(signing_id,collaboration_id)","listing_signing_collaboration(collaboration_id,seller_user_id,buyer_user_id)","listing_hr_collaboration_registration_buyer(signing_id,actual_buyer)","listing_hr_collaboration_side(actor_user_id,original_store,collaboration_id)","listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,reported_transfer_ms,submitted_ms)","listing_transfer_completion(completion_id,listing_id,signing_id,submission_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,transferred_ms,confirmed_ms)"};
        Object[][] values={{4,6,0,109,209},{draft,4,6,109,209},{signing,hold,draft,50,"APPROVED",2,109,700,declaration},{approval,hold,signing,4,2,123,1,2},{4,signing,hold},{signing,collaboration},{collaboration,109,103},{signing,103},{103,881,collaboration},{submitted,4,signing,approval,hold,2,1,109,declaration,3,4},{done,4,signing,submitted,approval,hold,2,1,126,declaration,3,5}};
        // 同一物理房的新交易沿用房源 ID，保留上一笔实际成交及独立佣金键。
        boolean existing=j.queryForObject("SELECT COUNT(*) FROM listing_info WHERE id=4",Integer.class)>0;
        if(existing)values[1][2]=j.queryForObject("SELECT version FROM listing_info WHERE id=4",Long.class);
        for(int i=existing?1:0;i<tables.length;i++)j.update("INSERT INTO "+tables[i]+" VALUES("+String.join(",",Collections.nCopies(values[i].length,"?"))+")",values[i]);
        if(!dual)j.update("DELETE FROM listing_signing_collaboration_registration WHERE signing_id=?",signing);
        prepare.accept(new DealKeys(signing,hold,approval,done,draft));
        tx.executeWithoutResult(st->{terms.freeze(4,signing,hold,50L,"2026-11-28",dual?103:109,dual?203:209,
           new ListingRegistrationDayStoreReceipt.Store(dual?7:8,dual?779:781,dual?1779:1781,1),109,209,new ListingRegistrationDayStoreReceipt.Store(8,781,1781,1),new BigDecimal("700.00"),declaration,"synthetic-auth-day-evidence",1);
           if(j.queryForObject("SELECT COUNT(*) FROM listing_signing_revision WHERE signing_id=? AND action='RESUBMIT' AND revision_after=3",Integer.class,signing)>0){
               byte[] corrected=j.queryForObject("SELECT request_hash FROM listing_signing_revision WHERE signing_id=? AND action='RESUBMIT' AND revision_after=3",byte[].class,signing);
               terms.recordCorrection(4,signing,hold,3,new BigDecimal("715.00"),corrected,2);
           }
           charge.recordCompletion(4,signing,done);});
        var by=j.queryForObject("SELECT commission_id FROM listing_commission_side WHERE signing_id=? AND fee_side='BUYER'",String.class,signing);
        var sl=j.queryForObject("SELECT commission_id FROM listing_commission_side WHERE signing_id=? AND fee_side='SELLER'",String.class,signing);
        return new Seed(signing,done,draft,collaboration,UUID.fromString(by),UUID.fromString(sl));
    }
}
