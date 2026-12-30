package com.bkanent.customer.service;

import com.bkanent.common.model.CustomerProfileDTO;
import com.bkanent.customer.model.CustomerDetailResponse;
import com.bkanent.customer.model.CustomerFavoriteRequest;
import com.bkanent.customer.model.CustomerFavoriteResponse;
import com.bkanent.customer.model.CustomerFollowRecordRequest;
import com.bkanent.customer.model.CustomerFollowRecordResponse;
import com.bkanent.customer.model.CustomerMatchResponse;
import com.bkanent.customer.model.CustomerQueryRequest;
import com.bkanent.customer.model.CustomerUpsertRequest;
import com.bkanent.customer.model.OwnerEntrustResponse;
import com.bkanent.customer.model.OwnerEntrustUpsertRequest;

import java.util.List;

/**
 * 客源客户管理服务接口。
 */
public interface CustomerManagementService {

    /**
     * 业务方法：createProfile。
     */
    CustomerProfileDTO createProfile(CustomerUpsertRequest request);

    /**
     * 业务方法：updateProfile。
     */
    CustomerProfileDTO updateProfile(Long customerId, CustomerUpsertRequest request);

    /**
     * 业务方法：deleteProfile。
     */
    void deleteProfile(Long customerId);

    /**
     * 业务方法：getCustomerDetail。
     */
    CustomerDetailResponse getCustomerDetail(Long customerId);

    CustomerDetailResponse getCustomerRoleDetail(Long sourceProfileId,String roleCode);

    CustomerProfileDTO getProfileForRole(Long sourceProfileId,String roleCode);

    /** 只返回已获准实际角色来源的版本，不返回档案或身份认证材料。 */
    com.bkanent.common.customer.StudioCustomerRef.Fact studioRoleReference(long sourceProfileId,String type);

    /**
     * 业务方法：searchProfiles。
     */
    List<CustomerProfileDTO> searchProfiles(CustomerQueryRequest request);

    /**
     * 业务方法：addFollowRecord。
     */
    CustomerFollowRecordResponse addFollowRecord(Long customerId, CustomerFollowRecordRequest request);

    /**
     * 业务方法：listFollowRecords。
     */
    List<CustomerFollowRecordResponse> listFollowRecords(Long customerId);

    /**
     * 业务方法：matchListings。
     */
    List<CustomerMatchResponse> matchListings(Long customerId);

    /** 结构化匹配入口以原源真实角色版本为依据，不使用 Person ID 或旧成功回执扩权。 */
    long requireWorkflowMatchBuyer(Long customerId);
    /** 同一原买方授权下供内部匹配使用的最小档案字段，不新增档案读入口。 */
    record WorkflowMatchProfile(long roleVersion,String region,String layout,
            java.math.BigDecimal budgetMin,java.math.BigDecimal budgetMax,com.fasterxml.jackson.databind.JsonNode formal) {}
    WorkflowMatchProfile workflowMatchProfile(Long customerId);
    long requireMatchRecordRole(Long customerId);
    long requireMemoryMatchRole(Long customerId,com.bkanent.common.authz.AuthorizationContext context);
    /** 当前明确结束落档，复用原档写围栏及实际买方角色真源。 */
    long requireDemandFinalizeRole(Long customerId);
    long requireDemandFinalizeHttpRole(Long customerId);


    /**
     * 业务方法：saveEntrust。
     */
    OwnerEntrustResponse saveEntrust(Long customerId, OwnerEntrustUpsertRequest request);

    /**
     * 业务方法：listEntrusts。
     */
    List<OwnerEntrustResponse> listEntrusts(Long customerId);

    /**
     * 业务方法：listExpiringEntrusts。
     */
    List<OwnerEntrustResponse> listExpiringEntrusts(int days);

    /**
     * 业务方法：addFavorite。
     */
    CustomerFavoriteResponse addFavorite(Long customerId, CustomerFavoriteRequest request);

    /**
     * 业务方法：removeFavorite。
     */
    void removeFavorite(Long customerId, Long listingId);

    /**
     * 业务方法：listFavorites。
     */
    List<CustomerFavoriteResponse> listFavorites(Long customerId);
}
