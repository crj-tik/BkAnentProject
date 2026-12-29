package com.bkanent.listing.service;

import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.rpc.ListingSalesFactsRpcServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.Message;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Map;
import java.util.function.Function;

/** 独立合成服务签名根，读现有同一真实Listing交易库；生产MQ适配器仅替换网络发送。 */
public class Sales41ListingProjectionStore implements AutoCloseable {
    public final KeyPair keys;
    public final String keyId="sales41-listing";
    public final ListingSalesFactsRpcServiceImpl provider;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final Path keyFile;
    public Sales41ListingProjectionStore(JdbcTemplate jdbc,PlatformTransactionManager tx,ListingCommissionTerms terms,
            String authorityId,KeyPair auth,KeyPair report) throws Exception {
        this(jdbc,tx,terms,authorityId,auth,report,KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
    }
    public Sales41ListingProjectionStore(JdbcTemplate jdbc,PlatformTransactionManager tx,ListingCommissionTerms terms,
            String authorityId,KeyPair auth,KeyPair report,KeyPair testKeys) throws Exception {
        this.jdbc=jdbc;
        keys=testKeys;
        keyFile=Files.createTempFile("sales41-isolated-listing-key-",".pem");
        try{
            Files.writeString(keyFile,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
            var props=new ListingAuthorizationProperties();props.setEnabled(true);
            props.setAuthorityPublicKeys(Map.of(authorityId,ServiceIdentityCrypto.encodePublicKey(auth.getPublic())));
            provider=new ListingSalesFactsRpcServiceImpl(new ListingSalesFactsService(jdbc,tx,terms),props,
                    ServiceIdentityCrypto.encodePublicKey(report.getPublic()),keyId,keyFile.toString());
            ReflectionTestUtils.setField(provider,"projectionEnabled",true);
        }catch(Exception failure){Files.deleteIfExists(keyFile);throw failure;}
    }
    /** 不启动/连接Broker，沿真正生产适配器的topic/tag/key和ACK判定。 */
    public ListingSalesEventDispatcher dispatcher(Function<Message,SendResult> transport){
        var controlled=new DefaultMQProducer("sales41-composed-controlled-producer"){
            @Override public SendResult send(Message message,long timeout){return transport.apply(message);}
        };
        var beans=new StaticListableBeanFactory();
        beans.addBean("transport",new ListingSalesEventMqConfiguration().listingSalesEventTransport(controlled));
        return new ListingSalesEventDispatcher(jdbc,json,beans.getBeanProvider(ListingSalesEventDispatcher.Transport.class),keyId,keyFile.toString());
    }
    @Override public void close()throws Exception{Files.deleteIfExists(keyFile);}
}
