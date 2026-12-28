package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.ViewingLifecycleController;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.authz.AuthzIngressFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.KeyPairGenerator;
import java.util.Map;

/** 独立 JVM 重新构建真实 Controller 与授权入口，只读取本轮关闭后的合成 H2 库。 */
public final class ViewingLifecycleColdProcessProbe {
    private ViewingLifecycleColdProcessProbe() {}

    public static void main(String[] args) throws Exception {
        if(args.length!=5 || !args[0].startsWith("jdbc:h2:file:") || !args[0].contains(";MODE=MySQL;DB_CLOSE_DELAY=0"))
            throw new IllegalArgumentException("isolated H2 fixture required");
        var dataSource=new DriverManagerDataSource(args[0],"sa","");
        var jdbc=new JdbcTemplate(dataSource);
        var lifecycle=new ViewingLifecycleService(jdbc,null,null,null,new JdbcTransactionManager(dataSource));
        var keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var mvc=MockMvcBuilders.standaloneSetup(new ViewingLifecycleController(lifecycle))
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new AuthzIngressFilter("/customers","customer-service", AuthzContract.MAX_BODY_BYTES,
                        Map.of("f",ServiceIdentityCrypto.encodePublicKey(keys.getPublic())))).build();
        var json=new ObjectMapper();
        String before="/customers/9/actual-viewings/"+args[1]+"/items/77/lifecycle/v1";
        String current="/customers/9/actual-viewings/"+args[3]+"/items/77/lifecycle/v1";
        for(String[] expected:new String[][]{{before,args[2]},{current,args[4]}}) {
            var response=mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",expected[0]+"/history","",21,41,CustomerActualViewingService.READ))
                    .andReturn().getResponse();
            if(response.getStatus()!=200 || !expected[1].equals(json.readTree(response.getContentAsByteArray()).at("/data/items/0/eventId").asText()))
                throw new IllegalStateException("lifecycle event unavailable after new process");
        }
        Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM customer_viewing_lifecycle_event",Integer.class);
        if(count==null || count!=2)throw new IllegalStateException("unexpected lifecycle writes");
        jdbc.execute("SHUTDOWN");
        System.out.println("VIEWING_LIFECYCLE_FRESH_JVM_SIGNED_READ_OK");
    }
}
