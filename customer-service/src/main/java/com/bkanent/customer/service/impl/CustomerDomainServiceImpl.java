package com.bkanent.customer.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.mapper.CustomerMapper;
import com.bkanent.customer.model.CustomerQueryRequest;
import com.bkanent.customer.service.CustomerDomainService;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 客户与业主档案领域服务实现。
 */
@Service
public class CustomerDomainServiceImpl extends ServiceImpl<CustomerMapper, CustomerEntity> implements CustomerDomainService {

    private CustomerProfileRoleStore profileRoles;

    @Autowired
    void bindProfileRoles(CustomerProfileRoleStore profileRoles) {
        this.profileRoles = profileRoles;
    }

    @Override
    public void assertCurrentProfileRole(CustomerEntity profile) {
        profileRoles.assertCurrent(profile);
    }

    @Override
    public void requireCurrentProfileRoleRead(CustomerEntity profile, String operation, String wideOperation) {
        currentProfileRoleReadVersion(profile, operation, wideOperation);
    }

    @Override
    public long currentProfileRoleReadVersion(CustomerEntity profile, String operation, String wideOperation) {
        return profileRoles.requireRead(profile, operation, wideOperation);
    }

    @Override
    public long requireRecordMatchRole(CustomerEntity profile,String operation,String wideOperation){
        return profileRoles.requireRead(profile,operation,wideOperation);
    }

    @Override
    public long requireWorkflowMatchRole(CustomerEntity profile) {
        return profileRoles.requireWorkflowMatch(profile);
    }
    @Override
    public long requireMemoryMatchRole(CustomerEntity profile,com.bkanent.common.authz.AuthorizationContext context){
        return profileRoles.requireMemoryMatch(profile,context);
    }

    @Override
    public long requireWorkflowDemandWriteRole(CustomerEntity profile) {
        return profileRoles.requireWorkflowDemandWrite(profile);
    }

    @Override
    public void confirmSignedProfileCreation(CustomerEntity profile) {
        profileRoles.confirmSignedCreation(profile);
    }

    @Override
    public List<CustomerEntity> searchProfiles(CustomerQueryRequest request, Long ownerUserId, Long legacyBrokerId) {
        LambdaQueryWrapper<CustomerEntity> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(StringUtils.hasText(request.profileType()), CustomerEntity::getProfileType, request.profileType());
        queryWrapper.eq(request.brokerId() != null, CustomerEntity::getBrokerId, request.brokerId());
        if (ownerUserId != null) {
            // 两侧候选取并集只为发现漂移；实际返回前必须通过原范围与角色真源双重核对。
            queryWrapper.and(scope -> {
                scope.eq(CustomerEntity::getOwnerUserId, ownerUserId)
                        .or(legacyBrokerId != null, legacy -> legacy.isNull(CustomerEntity::getOwnerUserId)
                                .eq(CustomerEntity::getBrokerId, legacyBrokerId));
                if (legacyBrokerId == null)
                    scope.or().apply("EXISTS (SELECT 1 FROM customer_profile_role r WHERE r.profile_id=customer_profile.id AND r.owner_user_id={0})", ownerUserId);
                else
                    scope.or().apply("EXISTS (SELECT 1 FROM customer_profile_role r WHERE r.profile_id=customer_profile.id AND (r.owner_user_id={0} OR (r.owner_user_id IS NULL AND r.broker_id={1})))", ownerUserId, legacyBrokerId);
            });
        }
        queryWrapper.eq(StringUtils.hasText(request.intention()), CustomerEntity::getIntention, request.intention());
        queryWrapper.ge(request.budgetMin() != null, CustomerEntity::getBudgetMax, request.budgetMin());
        queryWrapper.le(request.budgetMax() != null, CustomerEntity::getBudgetMin, request.budgetMax());
        if (StringUtils.hasText(request.keyword())) {
            queryWrapper.and(wrapper -> {
                wrapper.like(CustomerEntity::getName,request.keyword()).or().like(CustomerEntity::getMobile,request.keyword());
                // 业主用途搜索不以未授权或旧污染的买方偏好作为命中条件。
                if(!"OWNER".equalsIgnoreCase(request.profileType())) wrapper.or().like(CustomerEntity::getPreferredArea,request.keyword());
            });
        }
        queryWrapper.orderByDesc(CustomerEntity::getUpdatedAt);
        return list(queryWrapper);
    }
}
