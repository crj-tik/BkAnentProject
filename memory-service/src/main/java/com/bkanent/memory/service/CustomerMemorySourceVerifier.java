package com.bkanent.memory.service;
import com.bkanent.common.memory.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.nio.file.Path;

/** 原 Memory 验签之后，客户业务源仍由实际客户域签名复核。 */
@Component
public final class CustomerMemorySourceVerifier {
    @DubboReference(check=false,parameters={"serialization=fastjson2ctor"})
    private CustomerHistorySources customer;
    private final String keyId,keyFile;
    public CustomerMemorySourceVerifier(@Value("${memory.v2.customer-history-key-id:memory-service-current}") String keyId,
            @Value("${memory.v2.customer-history-private-key-file:}") String keyFile){
        this.keyId=keyId;this.keyFile=keyFile;
    }
    public void require(MemorySourceRef ref,MemoryRequestProof proof){
        if(customer==null||keyFile.isBlank()||proof==null||proof.authorizationContext()==null||proof.authorizationFreshness()==null)
            throw new MemoryException(MemoryErrorCode.FORBIDDEN);
        try{
            var check=new CustomerHistorySources.Check(ref,proof.authorizationContext(),proof.authorizationFreshness());
            var signed=CustomerHistorySources.sign("memory-service",CustomerHistorySources.digest(check),keyId,
                ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)));
            if(!customer.current(check,signed))throw new MemoryException(MemoryErrorCode.FORBIDDEN);
        }catch(MemoryException invalid){throw invalid;}catch(RuntimeException unavailable){throw new MemoryException(MemoryErrorCode.MEMORY_UNAVAILABLE);}
    }
}
