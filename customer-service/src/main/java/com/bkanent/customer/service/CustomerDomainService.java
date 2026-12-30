package com.bkanent.customer.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.model.CustomerQueryRequest;

import java.util.List;

/**
 * 客户与业主档案领域服务接口。
 */
public interface CustomerDomainService extends IService<CustomerEntity> {

    /**
     * 请求条件与服务端授权范围取交集。仅跨负责人读取可省略 ownerUserId。
     */
    List<CustomerEntity> searchProfiles(CustomerQueryRequest request, Long ownerUserId, Long legacyBrokerId);

    void assertCurrentProfileRole(CustomerEntity profile);

    void requireCurrentProfileRoleRead(CustomerEntity profile, String operation, String wideOperation);

    /** 与正式原档读使用同一角色及公司核验，仅附带实际角色源版本。 */
    long currentProfileRoleReadVersion(CustomerEntity profile, String operation, String wideOperation);

    long requireWorkflowMatchRole(CustomerEntity profile);
    long requireMemoryMatchRole(CustomerEntity profile,com.bkanent.common.authz.AuthorizationContext context);

    long requireWorkflowDemandWriteRole(CustomerEntity profile);

    long requireRecordMatchRole(CustomerEntity profile,String operation,String wideOperation);

    void confirmSignedProfileCreation(CustomerEntity profile);
}
