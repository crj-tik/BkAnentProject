package com.bkanent.agent.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StudioConversationHttpTest {
    private static final String BASE="/agent/studio/v3/conversations";
    private final ObjectMapper mapper=new ObjectMapper();
    private DriverManagerDataSource ds;
    private JdbcTemplate jdbc;
    private StudioIdentity identity;
    private StudioConversationService svc;
    private MockMvc mvc;
    @BeforeEach void setup(){
        ds=new DriverManagerDataSource("jdbc:h2:mem:v3-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE studio_work(work_id VARCHAR(64) PRIMARY KEY,owner_id VARCHAR(64) NOT NULL,title VARCHAR(200),goal TEXT,session_id VARCHAR(64) NOT NULL UNIQUE,created_at_ms BIGINT,updated_at_ms BIGINT)");
        jdbc.execute("CREATE TABLE studio_message(message_id VARCHAR(64) PRIMARY KEY,work_id VARCHAR(64),role VARCHAR(16),content LONGTEXT,request_id VARCHAR(128),created_at_ms BIGINT)");
        jdbc.execute("CREATE TABLE studio_run(work_id VARCHAR(64),owner_id VARCHAR(64),request_id VARCHAR(128),run_id VARCHAR(128),PRIMARY KEY(work_id,request_id))");
        work("orig","a",1);work("private","b",2);
        jdbc.update("INSERT INTO studio_run VALUES ('orig','a','r0','old-run')");
        jdbc.update("INSERT INTO studio_message VALUES ('m0','orig','assistant','历史正文','r0',100)");
        migrate();svc=new StudioConversationService(new StudioRepository(jdbc,new DataSourceTransactionManager(ds)),new StudioJson(mapper));
        identity=mock(StudioIdentity.class);when(identity.owner()).thenReturn("a");
        mvc=MockMvcBuilders.standaloneSetup(new StudioConversationController(identity,svc)).setControllerAdvice(new StudioExceptionHandler()).build();
    }
    private void migrate(){
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory", ".")).toAbsolutePath();
        Path file=root.resolve("sql/migrations/20261230_studio_v3_conversations.sql");if(!Files.exists(file))file=Path.of("../sql/migrations/20261230_studio_v3_conversations.sql");
        new ResourceDatabasePopulator(new FileSystemResource(file)).execute(ds);
    }
    private void work(String id,String owner,long time){jdbc.update("INSERT INTO studio_work VALUES (?,?,?,?,?,?,?)",id,owner,"标题"+id,"目标"+id,"session-"+id,time,time);}
    private String create(String req)throws Exception{
        var body=mvc.perform(post(BASE).contentType("application/json").content(mapper.writeValueAsBytes(Map.of("requestId",req,"title","买方跟进"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.latestWork").isEmpty()).andReturn().getResponse().getContentAsByteArray();
        return mapper.readTree(body).path("data").path("conversationId").asText();
    }
    @Test void createsEmptyConversationWithoutSyntheticWorkAndReplaysExactRequest()throws Exception{
        String id=create("new-x");assertThat(create("new-x")).isEqualTo(id);
        mvc.perform(post(BASE).contentType("application/json").content("{\"requestId\":\"new-x\",\"title\":\"不同\"}")).andExpect(status().isConflict());
        mvc.perform(post(BASE).contentType("application/json").content("{\"requestId\":\"fake\",\"ownerId\":\"b\"}")).andExpect(status().isBadRequest());
        mvc.perform(get(BASE+"/"+id+"/works")).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_work",Integer.class)).isEqualTo(2);
    }
    @Test void historyAndRunIdsPreservedAndNeverGroupedByGuess()throws Exception{
        migrate();mvc.perform(get(BASE+"/legacy:orig")).andExpect(status().isOk()).andExpect(jsonPath("$.data.latestWork.workId").value("orig"));
        mvc.perform(get(BASE+"/legacy:orig/messages")).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].messageId").value("m0")).andExpect(jsonPath("$.data.items[0].runId").value("old-run"));
        assertThat(jdbc.queryForObject("SELECT session_id FROM studio_work WHERE work_id='orig'",String.class)).isEqualTo("session-orig");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_conversation",Integer.class)).isEqualTo(2);
    }
    @Test void sameUserHasMultipleConversationsAndOtherOwnersAreNotDisclosed()throws Exception{
        create("another");mvc.perform(get(BASE)).andExpect(jsonPath("$.data.items.length()").value(2));
        for(String suffix:List.of("","/works","/messages")){
            for(String id:List.of("legacy:private","does-not-exist")){
                mvc.perform(get(BASE+"/"+id+suffix)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("CONVERSATION_NOT_FOUND"));
            }
        }
        mvc.perform(get(BASE).param("cursor","not|a|cursor")).andExpect(status().isBadRequest());
    }
    @Test void lateActivityDoesNotPromoteOlderWorkAndExistingLinkCannotMove()throws Exception{
        String id=create("all");work("earlier","a",20);work("later","a",30);svc.linkCreatedWork("a",id,"earlier");svc.linkCreatedWork("a",id,"later");
        jdbc.update("UPDATE studio_work SET updated_at_ms=900 WHERE work_id='earlier'");svc.touch("a",id,900);
        mvc.perform(get(BASE+"/"+id)).andExpect(jsonPath("$.data.latestWork.workId").value("later"));
        var res=mvc.perform(get(BASE+"/"+id+"/works").param("limit","1")).andExpect(jsonPath("$.data.items[0].workId").value("later")).andReturn();
        String cursor=mapper.readTree(res.getResponse().getContentAsByteArray()).at("/data/nextCursor").asText();
        mvc.perform(get(BASE+"/"+id+"/works").param("limit","1").param("cursor",cursor)).andExpect(jsonPath("$.data.items[0].workId").value("earlier")).andExpect(jsonPath("$.data.nextCursor").isEmpty());
        assertThatThrownBy(()->svc.linkCreatedWork("a",id,"private")).isInstanceOf(StudioException.class);
        assertThatThrownBy(()->svc.linkCreatedWork("a","legacy:orig","later")).isInstanceOf(StudioException.class);
        migrate();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_conversation WHERE conversation_id='legacy:later'",Integer.class)).isZero();
    }
    @Test void plainAndWorkMessagesAreBothChronologicalButIsolatedByConversation()throws Exception{
        String id=create("mix");work("linked","a",100);svc.linkCreatedWork("a",id,"linked");
        jdbc.update("INSERT INTO studio_v3_message VALUES ('m1','a',?,'r1','user','会话问答',90)",id);
        jdbc.update("INSERT INTO studio_message VALUES ('m2','linked','assistant','实际工作输出','r2',100)");
        var out=mvc.perform(get(BASE+"/"+id+"/messages")).andExpect(status().isOk()).andReturn();
        var items=mapper.readTree(out.getResponse().getContentAsByteArray()).at("/data/items");
        assertThat(items.size()).isEqualTo(2);assertThat(items.get(0).at("/workId").isNull()).isTrue();assertThat(items.get(1).at("/workId").asText()).isEqualTo("linked");
    }
    @Test void concurrentIdenticalCreationReturnsOneConversation()throws Exception{
        var pool=Executors.newFixedThreadPool(4);try{
            List<Callable<Object>> calls=Collections.nCopies(8,()->svc.create("a",Map.of("requestId","retry")).get("conversationId"));
            var ids=new HashSet<>();for(var run:pool.invokeAll(calls))ids.add(run.get(10,TimeUnit.SECONDS));assertThat(ids).hasSize(1);
        }finally{pool.shutdownNow();}
    }
}
