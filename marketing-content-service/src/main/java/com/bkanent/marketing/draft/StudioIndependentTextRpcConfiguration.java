package com.bkanent.marketing.draft;
import com.bkanent.common.rpc.StudioIndependentTextRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.config.MarketingAuthorizationProperties;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.security.PublicKey;
import java.util.*;
import java.nio.charset.StandardCharsets;
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="marketing.studio-v3.independent-text-enabled",havingValue="true")
public class StudioIndependentTextRpcConfiguration{
    @Bean ServiceBean<StudioIndependentTextRpcService> studioIndependentTextRpc(ApplicationContext ctx,JdbcTemplate db,
            PlatformTransactionManager tx,IndependentTextReviewController reviews,IndependentTextDepartmentApplicationController apps,
            StudioIndependentTextReceiptController receipts,MarketingAuthorizationProperties props,
            @Value("${marketing.studio-v3.independent-text-key-id:}") String kid,@Value("${marketing.studio-v3.independent-text-secret:}") String secret){
        if(!props.isEnabled())throw new IllegalStateException("原营销鉴权未开启");
        Map<String,PublicKey> authority=new LinkedHashMap<>();
        props.getAuthorityPublicKeys().forEach((k,v)->authority.put(k,ServiceIdentityCrypto.decodePublicKey(v)));
        var s=new ServiceBean<StudioIndependentTextRpcService>(ctx);s.setInterface(StudioIndependentTextRpcService.class);
        s.setVersion("1.0");s.setGroup("studio-independent-marketing-text");s.setSerialization("fastjson2ctor");s.setPreferSerialization("fastjson2ctor");
        s.setRef(new StudioIndependentTextProvider(db,tx,reviews,apps,receipts,authority,kid,secret.getBytes(StandardCharsets.UTF_8)));
        return s;
    }
}
