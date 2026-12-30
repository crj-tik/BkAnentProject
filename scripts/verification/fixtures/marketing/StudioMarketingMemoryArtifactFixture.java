package com.bkanent.agent.studio;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.common.agent.ArtifactCreateRequest;
import com.bkanent.memory.config.MemoryMetaObjectHandler;
import com.bkanent.memory.mapper.TaskArtifactMemoryMapper;
import com.bkanent.memory.service.TaskArtifactMemoryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/**
 * 仅组合测试：用真实 Memory 产物服务/Mapper 和原建表定义，代替进程内的列表。
 * Agent 中真实 RemoteTaskArtifactStore 通过受控 transport 调用此服务；权限由原 Work/Run
 * 和 SupervisorWorkflowQueryService 验证，不宣称启动了 Memory HTTP/Filter 或生产数据库。
 */
public final class StudioMarketingMemoryArtifactFixture {
    private StudioMarketingMemoryArtifactFixture(){}
    public static TaskArtifactMemoryService open(DataSource ds,ObjectMapper json)throws Exception{
        // 使用本次私有 H2 数据源，并仅执行原 Memory 产物表定义；不修改正式迁移。
        var filename=Path.of("sql/migrations/20261013_mysql_init_bootstrap.sql");
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".")).toAbsolutePath();
        Path file=root.resolve(filename);
        if(!Files.isRegularFile(file))file=Path.of("..").toAbsolutePath().resolve(filename);
        String migration=Files.readString(file),prefix="CREATE TABLE IF NOT EXISTS task_artifact_memory (";
        int begin=migration.indexOf(prefix),end=migration.indexOf(") ENGINE=",begin);
        if(begin<0||end<0)throw new IllegalStateException("原 Memory 产物迁移缺失");
        new JdbcTemplate(ds).execute(migration.substring(begin,end+1));
        var global=new GlobalConfig();global.setMetaObjectHandler(new MemoryMetaObjectHandler());
        var factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(new MybatisConfiguration());factory.setGlobalConfig(global);
        var sessionFactory=factory.getObject();sessionFactory.getConfiguration().addMapper(TaskArtifactMemoryMapper.class);
        return new TaskArtifactMemoryService(new SqlSessionTemplate(sessionFactory).getMapper(TaskArtifactMemoryMapper.class),json);
    }
    /** 单独快速验原 Memory Mapper 数据库写入、读取及错误 Run/Session，不调用任何营销写。 */
    public static void main(String[] args)throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:artifact-mkt-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
        var service=open(ds,new ObjectMapper());
        var content=Map.of("intent","generate_copy","draftText","合成原文案");
        var stored=service.create(new ArtifactCreateRequest("run-a","session-a","marketing-agent","marketing_result",1,content,Map.of("origin","synthetic-approved-test"),"trace-a"));
        var meta=stored.meta();String id=meta.artifactId();
        if(id==null||meta.createdAt()==null||!"trace-a".equals(meta.traceId())||!Integer.valueOf(1).equals(meta.version()))throw new IllegalStateException("原产物写回执不完整");
        if(!content.equals(service.getByArtifactId(id,"run-a","session-a").content())||service.listByTaskId("run-a","session-a").size()!=1
                ||service.getByArtifactId(id,"run-other","session-a")!=null||service.getByArtifactId(id,"run-a","session-other")!=null
                ||!service.listByTaskId("run-other","session-a").isEmpty()||!service.listByTaskId("run-a","session-other").isEmpty()
                ||new JdbcTemplate(ds).queryForObject("SELECT COUNT(*) FROM task_artifact_memory WHERE artifact_id=? AND version_no=1 AND task_id=? AND session_id=?",Long.class,id,"run-a","session-a")!=1L)
            throw new IllegalStateException("原产物持久化/精确归属验证失败");
        new JdbcTemplate(ds).execute("SHUTDOWN");
        System.out.println("PASS original Memory task_artifact_memory Mapper exact run/session, real UUID and persisted version");
    }
}
