package com.bkanent.interview.runtime;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.interview.OwnerTradeInterview;
import com.bkanent.common.skill.core.SkillRegistry;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import com.bkanent.interview.config.InterviewRuntimeProperties;
import com.bkanent.interview.entity.*;
import com.bkanent.interview.mapper.*;
import com.bkanent.interview.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实控制器、MyBatis、回执事务及既有运行/归集；合成邀请原事实、只替换远端来源与模型。 */
class OwnerTradeRespondRuntimeTest {
    final ObjectMapper json=new ObjectMapper();
    final String credential="or1_"+ "A".repeat(43);
    final String otherCredential="or1_"+ "B".repeat(43);
    final String participant=UUID.randomUUID().toString(),otherParticipant=UUID.randomUUID().toString();
    final String invite=UUID.randomUUID().toString(),otherInvite=UUID.randomUUID().toString();
    final String prefix="/interviews/external/owner-sessions/";
    JdbcTemplate jdbc;JdbcTransactionManager tx;SqlSessionTemplate sql;
    InterviewSessionMapper sessions; InterviewTurnMapper turns; InterviewQuestionMapper questions;
    InterviewAssetMapper assets; InterviewSessionStateMachine machine;
    InterviewTurnReceiptService receipts; InterviewRuntimeService runtime; InterviewPrepService prep;
    OwnerTradeInvitationService invitations; ChatModel model; MockMvc mvc; InterviewCollectionService collection;
    InterviewDirectorCommandMapper director;
    long now;
    @BeforeEach void setup()throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:owner-runtime-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
        jdbc=new JdbcTemplate(ds);tx=new JdbcTransactionManager(ds);now=System.currentTimeMillis();
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory"));
        String original=Files.readString(root.resolve("sql/migrations/20260929_interview_subagent.sql"));
        for(var name:List.of("interview_case","interview_question","interview_session","interview_turn","interview_asset"))table(original,name);
        jdbc.execute("ALTER TABLE interview_session ADD COLUMN created_by_user_id BIGINT");
        jdbc.execute("ALTER TABLE interview_case ADD COLUMN created_by_user_id BIGINT");
        for(String column:List.of("raw_content CLOB","content_hash CHAR(64)","content_revision INT","sanitization_revision INT","visibility VARCHAR(16)","publication_revision INT","approved_by_user_id BIGINT","published_at TIMESTAMP"))jdbc.execute("ALTER TABLE interview_asset ADD "+column);
        table(Files.readString(root.resolve("sql/migrations/20261228_interview_owner_trade_binding.sql")),"interview_owner_trade_binding");
        String guest=Files.readString(root.resolve("sql/migrations/20261229_interview_owner_invitations.sql"));
        table(guest,"interview_owner_invitation");table(guest,"interview_owner_respond_lease");
        table(Files.readString(root.resolve("sql/migrations/20261223_interview_turn_receipt.sql")),"interview_turn_receipt");
        // 按实际受管DDL执行新主体约束（H2 BOOL/字符集差异只作等价映射，真实MySQL仍上线门禁）。
        jdbc.execute("ALTER TABLE interview_turn_receipt ALTER COLUMN actor_id BIGINT NULL");
        jdbc.execute("ALTER TABLE interview_turn_receipt ALTER COLUMN accepted_at_ms BIGINT NULL");
        jdbc.execute("ALTER TABLE interview_turn_receipt ALTER COLUMN input_hash CHAR(64) NULL");
        for(String column:List.of("receipt_origin VARCHAR(24) DEFAULT 'NATIVE' NOT NULL","source_input_turn_id BIGINT","source_reply_turn_id BIGINT","source_reply_hash CHAR(64)","external_participant_id CHAR(36)"))jdbc.execute("ALTER TABLE interview_turn_receipt ADD "+column);
        String migration=Files.readString(root.resolve("sql/migrations/20261229_interview_external_respond_receipts.sql"));
        String check=migration.substring(migration.indexOf("ADD CONSTRAINT ck_interview_turn_origin_binding"),migration.indexOf(")',\n 'DO 0'")+1).replace("''","'").replace("BINARY ","");
        jdbc.execute("ALTER TABLE interview_turn_receipt "+check);
        var m=new MybatisSqlSessionFactoryBean();m.setDataSource(ds);var config=new MybatisConfiguration();m.setConfiguration(config);
        var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();
        global.setMetaObjectHandler(new com.bkanent.interview.config.InterviewMetaObjectHandler());m.setGlobalConfig(global);
        var factory=m.getObject();
        for(var cl:List.of(InterviewSessionMapper.class,InterviewTurnMapper.class,InterviewQuestionMapper.class,InterviewAssetMapper.class,InterviewCaseMapper.class))
            factory.getConfiguration().addMapper(cl);
        sql=new SqlSessionTemplate(factory);sessions=sql.getMapper(InterviewSessionMapper.class);turns=sql.getMapper(InterviewTurnMapper.class);
        questions=sql.getMapper(InterviewQuestionMapper.class);assets=sql.getMapper(InterviewAssetMapper.class);
        var binding=new OwnerTradeInterviewBindingStore(jdbc);
        for(long session:List.of(11L,12L)){
            jdbc.update("INSERT INTO interview_case(id,scene,respondent_role,objective,respondent_name,creator_work_no,created_by_user_id) VALUES (?,'SECOND_HAND_PARTY','SELLER','合成交易反馈','合成业主甲','SYNTHETIC',123)",session+100);
            jdbc.update("INSERT INTO interview_session(id,case_id,status,entry_source,creator_work_no,created_by_user_id,reference_minutes) VALUES (?,?,'QUESTIONS_CONFIRMED','OWNER_TRADE','SYNTHETIC',123,20)",session,session+100);
            jdbc.update("INSERT INTO interview_question(case_id,outline_route,seq_no,content,confirmed,depth_limit,is_core) VALUES (?,'T1',1,'合成业主甲对服务有什么感受？',1,4,1)",session+100);
            var signing=UUID.randomUUID();var completion=UUID.randomUUID();var attestation=UUID.randomUUID().toString();
            var facts=new OwnerTradeInterview.Facts(101,signing,completion,21,attestation,5,101,9000,null,null,
                    OwnerTradeInterview.sourceRef(101,signing,completion,21,attestation,5,101,9000,"c".repeat(64),null,null),OwnerTradeInterview.Outcome.SUCCESS);
            jdbc.update("""
                INSERT INTO interview_owner_trade_binding(session_id,case_id,creator_user_id,company_id,broker_id,request_id,request_hash,
                    listing_id,signing_id,completion_id,seller_profile_id,formal_attestation_id,identity_revision,original_source_ref,
                    original_outcome,completed_ms,void_confirmation_id,voided_ms,verified_ms,permission_revision,credential_epoch)
                VALUES(?,?,123,101,41,?,?,101,?,?,21,?,5,?,'SUCCESS',9000,NULL,NULL,10000,1,0)
                """,session,session+100,"open-"+session,"f".repeat(64),signing.toString(),completion.toString(),attestation,facts.sourceRef());
            insertInvite(session,session==11?invite:otherInvite,session==11?participant:otherParticipant,1,facts,session==11?credential:otherCredential);
        }
        var auth=mock(InterviewAuthorizationService.class);when(auth.isEnabled()).thenReturn(true);
        when(auth.isOwnerTrade(anyLong())).thenReturn(true);when(auth.requireSession(anyLong())).thenAnswer(i->sessions.selectById(i.getArgument(0)));
        invitations=new OwnerTradeInvitationService(jdbc,binding,mock(InterviewOwnerTradeSourceClient.class),auth,tx,mock(ObjectProvider.class),true);
        machine=new InterviewSessionStateMachine(sessions);ReflectionTestUtils.setField(machine,"jdbc",jdbc);ReflectionTestUtils.setField(machine,"ownerInvitations",invitations);
        var props=new InterviewRuntimeProperties();var participants=mock(InterviewParticipantService.class);
        prep=new InterviewPrepService(sql.getMapper(InterviewCaseMapper.class),mock(InterviewPrepCardMapper.class),questions,sessions,participants,auth,props,machine);
        model=mock(ChatModel.class);director=mock(InterviewDirectorCommandMapper.class);
        runtime=new InterviewRuntimeService(model,mock(SkillRegistry.class),sessions,questions,turns,director,prep,machine,props,new InterviewAuthorizationProperties(),participants);
        receipts=new InterviewTurnReceiptService(jdbc,tx,runtime);
        collection=new InterviewCollectionService(sessions,turns,assets,machine);
        var beans=new StaticListableBeanFactory();beans.addBean("ownerInvitations",invitations);
        mvc=MockMvcBuilders.standaloneSetup(new OwnerTradeRespondController(beans.getBeanProvider(OwnerTradeInvitationService.class),sessions,prep,receipts)).build();
    }
    private void table(String migration,String name){
        var m=Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS "+name+" \\((.*?)\\) ENGINE=InnoDB").matcher(migration);
        assertThat(m.find()).isTrue();
        String body=m.group(1).replaceAll(" CHARACTER SET ascii COLLATE ascii_(?:bin|general_ci)","").replace("MEDIUMTEXT","CLOB").replace(" JSON"," CLOB");
        jdbc.execute("CREATE TABLE "+name+" ("+body+")");
    }
    private void insertInvite(long session,String id,String person,long revision,OwnerTradeInterview.Facts f,String raw){
        jdbc.update("""
           INSERT INTO interview_owner_invitation(invitation_id,session_id,participant_id,relation_revision,creator_user_id,company_id,
              subject_type,subject_ref,deal_ref,completion_ref,identity_revision,original_source_ref,request_id,request_hash,secret_hash,
              issued_ms,expires_ms,permission_revision,credential_epoch,delivery_status)
           VALUES (?,?,?,?,123,101,'CUSTOMER_PROFILE',?,?,?,?,?,?,?, ?,?,?,1,0,'NOT_REQUESTED')
           """,id,session,person,revision,f.sellerProfileId(),f.signingId().toString(),f.completionId().toString(),f.identityRevision(),f.sourceRef(),"create-"+id,"d".repeat(64),digest(id),now-1000,now+600000);
        jdbc.update("""
           INSERT INTO interview_owner_respond_lease(credential_hash,invitation_id,session_id,participant_id,relation_revision,purpose,issued_ms,expires_ms)
           VALUES (?,?,?,?,?,'RESPOND',?,?)
           """,digest(raw),id,session,person,revision,now-500,now+300000);
    }
    private static String digest(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.UTF_8));}
    private void start(long id){new TransactionTemplate(tx).executeWithoutResult(s->machine.startOwnerTrade(id,()->{}));}
    private MvcResult send(long session,String token,String key,String text)throws Exception{
        var result=mvc.perform(post(prefix+session+"/turns").header(OwnerTradeRespondController.HEADER,token)
                .header("x-req-id",key).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("content",text,"idempotencyKey",key)))).andReturn();
        if(result.getRequest().isAsyncStarted())result=mvc.perform(asyncDispatch(result)).andReturn();
        return result;
    }
    private String body(MvcResult r)throws Exception{return r.getResponse().getContentAsString(StandardCharsets.UTF_8);}
    private void revoke(){
        var independent=new TransactionTemplate(tx);independent.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.executeWithoutResult(s->jdbc.update("UPDATE interview_owner_invitation SET revoked_ms=?,revoked_by_user_id=123 WHERE invitation_id=?",System.currentTimeMillis(),invite));
    }
    private ChatResponse reply(String text){return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));}
    @Test void realRuntimeSameSceneReplayModelSanitizationNaturalCloseAndPrivateArchive()throws Exception{
        assertThatThrownBy(()->machine.transition(11L,InterviewSessionStateMachine.IN_PROGRESS,InterviewSessionStateMachine.Actor.GOVERNANCE)).isInstanceOf(InterviewSessionStateMachine.IllegalTransitionException.class);
        start(11);assertThat(sessions.selectById(11L).getStatus()).isEqualTo("IN_PROGRESS");
        mvc.perform(get(prefix+"11/current").header(OwnerTradeRespondController.HEADER,credential)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.canRespond").value(true)).andExpect(jsonPath("$.data.identityAssurance").value("LINK_HOLDER_NOT_IDENTITY_VERIFIED"))
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("合成业主甲"))));
        mvc.perform(get(prefix+"12/current").header(OwnerTradeRespondController.HEADER,credential)).andExpect(status().isForbidden());
        when(model.stream(any(Prompt.class))).thenAnswer(i->{
            Prompt supplied=i.getArgument(0);
            assertThat(supplied.getInstructions().stream().map(org.springframework.ai.chat.messages.Message::getText).toList().toString()).doesNotContain("合成业主甲","13800000000",credential);
            return Flux.just(reply("哪一个环节需要进一步改进？"));
        });
        String key=UUID.randomUUID().toString(),end=UUID.randomUUID().toString();
        var first=send(11,credential,key,"合成业主甲的电话13800000000，我认为服务不错");
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(first)).contains("哪一个环节需要进一步改进");
        assertThat(jdbc.queryForObject("SELECT receipt_origin FROM interview_turn_receipt WHERE request_key=?",String.class,key)).isEqualTo("EXTERNAL_RESPOND");
        assertThat(jdbc.queryForObject("SELECT actor_id FROM interview_turn_receipt WHERE request_key=?",Long.class,key)).isNull();
        assertThat(jdbc.queryForObject("SELECT external_participant_id FROM interview_turn_receipt WHERE request_key=?",String.class,key)).isEqualTo(participant);
        assertThat(body(send(11,credential,key,"合成业主甲的电话13800000000，我认为服务不错"))).contains("哪一个环节");
        verify(model,times(1)).stream(any(Prompt.class));verifyNoInteractions(director);
        assertThat(send(11,credential,UUID.randomUUID().toString(),credential).getResponse().getStatus()).isEqualTo(400);
        assertThatThrownBy(()->runtime.handleRespondentTurn(11L,"绕旧入口",UUID.randomUUID().toString())).isInstanceOf(AuthzException.class);
        mvc.perform(get(prefix+"12/replies/"+key).header(OwnerTradeRespondController.HEADER,otherCredential)).andExpect(status().isNotFound());
        assertThat(body(send(11,credential,end,"谢谢，再见"))).contains("[CLOSED]");
        assertThat(sessions.selectById(11L).getStatus()).isEqualTo("CLOSING_LOCKED");
        assertThat(machine.canCollect(sessions.selectById(11L))).isTrue();
        var asset=new TransactionTemplate(tx).execute(s->collection.collect(sessions.selectById(11L)));
        assertThat(asset.getVisibility()).isEqualTo("PRIVATE");assertThat(asset.getRawContent()).isNull();
        assertThat(asset.getContent()).doesNotContain(credential,"合成业主甲","13800000000");
        assertThat(sessions.selectById(11L).getStatus()).isEqualTo("ARCHIVED");
        mvc.perform(get(prefix+"11/current").header(OwnerTradeRespondController.HEADER,credential)).andExpect(status().isOk()).andExpect(jsonPath("$.data.canRespond").value(false));
        mvc.perform(get(prefix+"11/replies/"+end).header(OwnerTradeRespondController.HEADER,credential)).andExpect(status().isOk()).andExpect(jsonPath("$.data.closed").value(true));
        assertThat(body(send(11,credential,UUID.randomUUID().toString(),"已经关闭仍提交"))).contains("INTERVIEW_AUTHORIZATION_DENIED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_turn WHERE session_id=11",Long.class)).isEqualTo(4);
        revoke();mvc.perform(get(prefix+"11/replies/"+end).header(OwnerTradeRespondController.HEADER,credential)).andExpect(status().isForbidden());
    }
    @Test void revocationDuringActualModelRollsBackTurnAndBlocksReply()throws Exception{
        start(11);String key=UUID.randomUUID().toString();
        when(model.stream(any(Prompt.class))).thenAnswer(i->{revoke();return Flux.just(reply("合成回应"));});
        var response=send(11,credential,key,"实际合成回答尚未完毕");
        assertThat(response.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(response)).doesNotContain("合成回应");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_turn WHERE session_id=11",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_turn_receipt WHERE request_key=? AND receipt_status='FAILED' AND reply IS NULL AND actor_id IS NULL",Long.class,key)).isEqualTo(1);
        mvc.perform(get(prefix+"11/replies/"+key).header(OwnerTradeRespondController.HEADER,credential)).andExpect(status().isForbidden());
        verify(model,times(1)).stream(any(Prompt.class));
    }
}
