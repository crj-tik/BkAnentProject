package com.bkanent.memory.service;
import com.bkanent.common.memory.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.memory.config.*;
import com.bkanent.memory.rpc.MemoryV2RpcServiceImpl;
import java.security.KeyPair;
import java.nio.file.*;
import java.util.*;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import static org.mockito.Mockito.*;

/** 真实持久Memory与源域签名适配器的受控联验，不用假grant或外网。 */
public final class CustomerHistoryMemoryFixture {
    public final MemoryV2RpcService rpc;
    public final org.springframework.jdbc.core.JdbcTemplate jdbc;
    public CustomerHistoryMemoryFixture(CustomerHistorySources customer,KeyPair authority,KeyPair agent,KeyPair receiver,String memoryKey) throws Exception{
        var base=new MemoryRagTestSupport();jdbc=base.jdbc;
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".."));
        try(var connection=jdbc.getDataSource().getConnection()){
            for(String file:List.of("20261019_memory_v2_request_nonce.sql","20261019_memory_share_authorization.sql",
                    "20261019_memory_v2_archive.sql","20261019_memory_writer_fence.sql","20261021_memory_shared_export_runtime.sql")){
                String sql=Files.readString(root.resolve("sql/migrations/"+file)).replace("USE bk_memory;","")
                    .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","");
                ScriptUtils.executeSqlScript(connection,new ByteArrayResource(sql.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
        }
        var mapper=JsonMapper.builder().addModule(new JavaTimeModule()).build();
        var archive=new MemoryArchiveStore(jdbc,mapper);var sharing=new MemorySharingStore(jdbc,mapper);var policy=new MemoryAccessPolicy();
        var props=new MemoryV2SecurityProperties();props.setAuthorizationContextEnabled(true);
        props.setAuthzAuthorityPublicKeys(Map.of("fixture-auth",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var agentCaller=new MemoryV2SecurityProperties.TrustedCaller();agentCaller.setPublicKeys(Map.of("fixture-agent",ServiceIdentityCrypto.encodePublicKey(agent.getPublic())));
        agentCaller.setAllowedAgentsByDomain(Map.of("supervisor",Set.of("supervisor-agent")));
        var recipient=new MemoryV2SecurityProperties.TrustedCaller();recipient.setPublicKeys(Map.of("fixture-customer",ServiceIdentityCrypto.encodePublicKey(receiver.getPublic())));
        recipient.setAllowedAgentsByDomain(Map.of("customer",Set.of("customer-agent")));
        props.setTrustedCallers(Map.of("agent-service",agentCaller,"customer-service",recipient));
        var security=new MemoryV2RequestSecurity(props,mock(com.bkanent.common.rpc.AuthPermissionRpcService.class),new MemoryV2ReplayGuard(jdbc));
        var sources=new MemorySourceAuthorizer(archive,sharing,policy,props);
        var verifier=new CustomerMemorySourceVerifier("fixture-memory",memoryKey);ReflectionTestUtils.setField(verifier,"customer",customer);
        ReflectionTestUtils.setField(sources,"customerHistory",verifier);
        var manager=new DataSourceTransactionManager(jdbc.getDataSource());
        var sharingProperties=new MemorySharingProperties();sharingProperties.setEnabled(true);
        var writer=new MemorySharingWriteService(jdbc,archive,sharing,policy,sources,security,sharingProperties,
                new MemorySharePayloadPolicy(sharingProperties),new MemoryV2RagProjectionService(base.projection,base.properties,jdbc),manager);
        var reader=new MemorySharingAccessService(security,policy,sharing,sources,manager);
        var beans=new StaticListableBeanFactory(Map.of("writer",writer));
        rpc=new MemoryV2RpcServiceImpl(null,reader,security,null,null,beans.getBeanProvider(MemoryExperienceService.class),
                beans.getBeanProvider(MemorySharingWriteService.class),beans.getBeanProvider(MemoryCollaborationSearchService.class));
    }
    public MemoryV2RpcService rpc(){return rpc;}
}
