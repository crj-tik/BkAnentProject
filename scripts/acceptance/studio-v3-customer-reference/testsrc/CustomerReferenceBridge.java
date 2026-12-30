package com.bkanent.customer.service.impl;

import com.bkanent.common.rpc.CustomerStudioReferenceRpcService;
import com.bkanent.customer.controller.*;
import com.bkanent.customer.service.*;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import java.util.*;
import java.security.SecureRandom;

/** 测试桥接实际 Customer Controller 与同一个 H2 真源；未登记合成身份证，不写业务资料。 */
public final class CustomerReferenceBridge implements AutoCloseable {
 private final StudioCustomerReferenceRehearsal fixture;
 public final CustomerAuthorizationProperties policy=new CustomerAuthorizationProperties();
 private final CustomerPersonRoleProjectionService projections;
 public CustomerReferenceBridge(Map<String,String> authorityKeys,String keyId,String secret)throws Exception{
    fixture=StudioCustomerReferenceRehearsal.open(authorityKeys,keyId,secret);
    policy.setEnabled(true);policy.setAuthorityPublicKeys(authorityKeys);
    // 原人物视图会检查真实证件关联；本轮无这类证据，因此保持未认证，不以同人测试源伪造证件。
    fixture.jdbc.execute("ALTER TABLE customer_profile ADD identity_revision BIGINT DEFAULT 0");
    fixture.jdbc.execute("ALTER TABLE customer_person_source ADD provisional_person_id VARCHAR(36)");
    fixture.jdbc.execute("CREATE TABLE customer_person_identity(person_id VARCHAR(36),canonical_profile_id BIGINT,current_attestation_id VARCHAR(36))");
    fixture.jdbc.execute("CREATE TABLE customer_person(person_id VARCHAR(36),anchor_profile_id BIGINT,name VARCHAR(100))");
    byte[] isolatedKey=new byte[32];new SecureRandom().nextBytes(isolatedKey);
    var people=new CustomerPersonStore(fixture.jdbc);
    var identities=new CustomerIdentityAttestationService(fixture.jdbc,Base64.getEncoder().encodeToString(isolatedKey));
    projections=new CustomerPersonRoleProjectionService(fixture.management,people,identities);
 }
 public CustomerController profiles(){return new CustomerController(fixture.management,null);}
 public CustomerPersonRoleController people(){return new CustomerPersonRoleController(projections);}
 public CustomerBuyerProjectRelationController relations(){return new CustomerBuyerProjectRelationController(fixture.relations);}
 public CustomerStudioReferenceRpcService rpc(){return fixture.rpc();}
 public Map<String,Object> witness(){
    return Map.of("profileCount",fixture.jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile",Long.class),
        "roleCount",fixture.jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile_role",Long.class),
        "relationCount",fixture.jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_relationship",Long.class),
        "currentAssignmentWrites",fixture.jdbc.queryForObject("SELECT COUNT(*) FROM customer_buyer_project_current",Long.class),
        "demandRevisionCount",fixture.jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_revision",Long.class),
        "lastRoleVersions",fixture.jdbc.queryForList("SELECT profile_id,role_code,role_version FROM customer_profile_role ORDER BY profile_id"));
 }
 @Override public void close(){fixture.close();}
}
