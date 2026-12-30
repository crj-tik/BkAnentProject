package com.bkanent.customer.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.bkanent.common.rag.ListingOwnerEntrustCheck;
import com.bkanent.customer.service.ListingInquiryVerifyClient;
import java.util.Objects;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.CustomerProfileDTO;
import com.bkanent.common.customer.StudioCustomerRef;
import com.bkanent.common.model.ListingDTO;
import com.bkanent.common.rpc.ListingMasterRpcService;
import com.bkanent.customer.converter.CustomerConverter;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.entity.CustomerFavoriteListingEntity;
import com.bkanent.customer.entity.CustomerFollowRecordEntity;
import com.bkanent.customer.entity.CustomerListingInquiryEntity;
import com.bkanent.customer.entity.OwnerEntrustRecordEntity;
import com.bkanent.customer.enums.CustomerProfileTypeEnum;
import com.bkanent.customer.enums.EntrustStatusEnum;
import com.bkanent.customer.enums.FollowTypeEnum;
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
import com.bkanent.customer.service.CustomerDomainService;
import com.bkanent.customer.service.CustomerFavoriteListingDomainService;
import com.bkanent.customer.service.CustomerFollowRecordDomainService;
import com.bkanent.customer.service.CustomerListingInquiryDomainService;
import com.bkanent.customer.service.CustomerManagementService;
import com.bkanent.customer.service.CustomerProfileCreationOrigin;
import org.springframework.beans.factory.annotation.Autowired;
import com.bkanent.customer.service.OwnerEntrustRecordDomainService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 客源客户管理服务实现。
 */
@Service
public class CustomerManagementServiceImpl implements CustomerManagementService {

    private static final Logger log = LoggerFactory.getLogger(CustomerManagementServiceImpl.class);

    private final CustomerDomainService customerDomainService;
    private final CustomerFollowRecordDomainService followRecordDomainService;
    private final OwnerEntrustRecordDomainService ownerEntrustRecordDomainService;
    private final CustomerFavoriteListingDomainService favoriteListingDomainService;
    private final CustomerConverter customerConverter;
    private final CustomerListingInquiryDomainService inquiryDomainService;

    private final com.bkanent.customer.service.ListingReadClient listingReadClient;

    public CustomerManagementServiceImpl(CustomerDomainService customerDomainService,
                                         CustomerFollowRecordDomainService followRecordDomainService,
                                         OwnerEntrustRecordDomainService ownerEntrustRecordDomainService,
                                         CustomerFavoriteListingDomainService favoriteListingDomainService,
                                         CustomerConverter customerConverter,
                                         com.bkanent.customer.service.ListingReadClient listingReadClient,
                                         CustomerListingInquiryDomainService inquiryDomainService) {
        this.listingReadClient = listingReadClient;
        this.customerDomainService = customerDomainService;
        this.followRecordDomainService = followRecordDomainService;
        this.ownerEntrustRecordDomainService = ownerEntrustRecordDomainService;
        this.favoriteListingDomainService = favoriteListingDomainService;
        this.customerConverter = customerConverter;
        this.inquiryDomainService = inquiryDomainService;
    }

    private com.bkanent.customer.service.CustomerHrCaseBusinessFence caseFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCaseFence(com.bkanent.customer.service.CustomerHrCaseBusinessFence fence) { this.caseFence=fence; }

    private com.bkanent.customer.service.CustomerHrCreationCoverage hrCreationCoverage;
    private com.bkanent.customer.service.CustomerHrLifecycleCoverage hrLifecycleCoverage;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setHrLifecycleCoverage(com.bkanent.customer.service.CustomerHrLifecycleCoverage coverage) {
        this.hrLifecycleCoverage=coverage;
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setHrCreationCoverage(com.bkanent.customer.service.CustomerHrCreationCoverage coverage) {
        this.hrCreationCoverage=coverage;
    }

    private ListingInquiryVerifyClient entrustListings;

    @Autowired
    void bindEntrustListings(ListingInquiryVerifyClient listings) { this.entrustListings = listings; }

    private com.bkanent.customer.service.CustomerPersonStore personStore;

    @Autowired
    void bindPersonStore(com.bkanent.customer.service.CustomerPersonStore store) { this.personStore=store; }

    private CustomerProfileCreationOrigin profileCreationOrigin;

    @Autowired
    void bindProfileCreationOrigin(CustomerProfileCreationOrigin origin) {
        this.profileCreationOrigin = origin;
    }

    private com.bkanent.customer.service.CustomerDemandRevisionStore demandRevisions;
    @Autowired
    void bindDemandRevisions(com.bkanent.customer.service.CustomerDemandRevisionStore revisions) {
        this.demandRevisions=revisions;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CustomerProfileDTO createProfile(CustomerUpsertRequest request) {
        requireOperation("customer.create", null);
        validateProfileRequest(request);
        long brokerId = com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity();
        requireSubmittedBroker(request.brokerId(), brokerId);
        if(caseFence!=null)caseFence.checkProfileAdmission();
        CustomerEntity entity = new CustomerEntity();
        entity.setBrokerId(brokerId);
        entity.setOwnerUserId(com.bkanent.common.authz.AuthzRequestScope.actorId());
        applyProfile(entity, request);
        if (!customerDomainService.save(entity))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        customerDomainService.confirmSignedProfileCreation(entity);
        if(personStore!=null) personStore.initialize(entity.getId(),entity.getProfileType());
        if (profileCreationOrigin != null) profileCreationOrigin.record(entity);
        if (hrCreationCoverage != null) hrCreationCoverage.profile(entity.getId());
        if (demandRevisions!=null&&"CUSTOMER".equalsIgnoreCase(entity.getProfileType())) demandRevisions.created(entity.getId());
        log.info("新增客户档案成功，customerId={}，姓名={}", entity.getId(), entity.getName());
        return profileView(entity);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CustomerProfileDTO updateProfile(Long customerId, CustomerUpsertRequest request) {
        validateProfileRequest(request);
        CustomerEntity entity = requireCustomer(customerId, "customer.update.own", "customer.update.all");
        if (request.brokerId() != null && !request.brokerId().equals(entity.getBrokerId())) deny();
        customerDomainService.assertCurrentProfileRole(entity);
        // 普通单角色档案编辑不得替换实际业务角色；后续追加角色另走正式入口。
        if (!request.profileType().equalsIgnoreCase(entity.getProfileType()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        boolean buyerDemand=demandRevisions!=null&&"CUSTOMER".equalsIgnoreCase(entity.getProfileType());
        if(buyerDemand)demandRevisions.beforeEdit(entity);
        applyProfile(entity, request);
        customerDomainService.updateById(entity);
        if(buyerDemand)demandRevisions.afterEdit(customerId,request.expectedDemandVersion());
        if(personStore!=null) personStore.syncUnsharedBasics(entity.getId(),entity.getProfileType());
        log.info("更新客户档案成功，customerId={}", customerId);
        return profileView(entity);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteProfile(Long customerId) {
        requireCustomer(customerId, "customer.delete.own", "customer.delete.all");
        boolean removed=customerDomainService.removeById(customerId);
        if (removed && hrLifecycleCoverage!=null) hrLifecycleCoverage.profileDeleted(customerId);
        log.info("删除客户档案成功，customerId={}", customerId);
    }

    @Override
    public CustomerDetailResponse getCustomerDetail(Long customerId) {
        CustomerEntity entity = requireReadableCustomer(customerId, ReadAction.PROFILE);
        return new CustomerDetailResponse(
                profileView(entity),
                ReadAction.FOLLOW.permits(entity, customerDomainService) ? readFollowRecords(customerId) : List.of(),
                ReadAction.ENTRUST.permits(entity, customerDomainService) ? readEntrusts(customerId) : List.of(),
                ReadAction.FAVORITE.permits(entity, customerDomainService) ? readFavorites(customerId) : List.of()
        );
    }

    @Override
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public CustomerDetailResponse getCustomerRoleDetail(Long sourceProfileId,String roleCode) {
        requireRoleCode(roleCode);
        requireVisiblePersonRoleSource(sourceProfileId,roleCode);
        CustomerEntity source=requireReadableCustomer(sourceProfileId,ReadAction.PROFILE);
        if(!roleCode.equalsIgnoreCase(source.getProfileType())) deny();
        boolean buyer="CUSTOMER".equals(roleCode);
        return new CustomerDetailResponse(roleProfile(profileView(source),roleCode),
                ReadAction.FOLLOW.permits(source, customerDomainService)?readFollowRecords(sourceProfileId):List.of(),
                !buyer && ReadAction.ENTRUST.permits(source, customerDomainService)?readEntrusts(sourceProfileId):List.of(),
                buyer && ReadAction.FAVORITE.permits(source, customerDomainService)?readFavorites(sourceProfileId):List.of());
    }

    @Override
    public CustomerProfileDTO getProfileForRole(Long sourceProfileId,String roleCode) {
        return roleProfile(profileView(readRoleSource(sourceProfileId,roleCode)),roleCode);
    }

    private CustomerEntity readRoleSource(Long sourceProfileId,String roleCode) {
        requireRoleCode(roleCode);
        requireVisiblePersonRoleSource(sourceProfileId,roleCode);
        CustomerEntity source=requireReadableCustomer(sourceProfileId,ReadAction.PROFILE);
        if(!roleCode.equalsIgnoreCase(source.getProfileType())) deny();
        return source;
    }

    @Override
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public StudioCustomerRef.Fact studioRoleReference(long sourceProfileId,String type) {
        String role=StudioCustomerRef.BUYER.equals(type)?"CUSTOMER":StudioCustomerRef.OWNER.equals(type)?"OWNER":null;
        requireRoleCode(role);
        // 原手工按角色明细先核当前可见源、原权限、真实角色及 HR 围栏；不查同人其他业务资料。
        var source=readRoleSource(sourceProfileId,role);
        String op=ReadAction.PROFILE.requireOperation();
        long roleVersion=customerDomainService.currentProfileRoleReadVersion(source,op,
                ReadAction.PROFILE.acrossOwners(op)?ReadAction.PROFILE.all:null);
        if(source.getId()!=sourceProfileId||roleVersion<1)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        Long demandVersion=null;
        if("CUSTOMER".equals(role)&&demandRevisions!=null){
            // 只读取原档已存在的需求版本头；不据此认定项目正式结束，不触发 observe 或输出需求原文。
            var existing=demandRevisions.published(sourceProfileId);
            if(existing!=null)demandVersion=existing.version();
        }
        return new StudioCustomerRef.Fact(type,sourceProfileId,roleVersion,demandVersion,null,null,null);
    }

    private void requireVisiblePersonRoleSource(Long sourceProfileId,String roleCode){
        ReadAction.PROFILE.requireOperation();
        if(sourceProfileId==null || sourceProfileId<=0 || personStore==null
                || personStore.visibleRoleSource(sourceProfileId,roleCode).isEmpty()) deny();
    }

    private static void requireRoleCode(String roleCode){
        if(!"CUSTOMER".equals(roleCode) && !"OWNER".equals(roleCode))
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
    }

    private CustomerProfileDTO profileView(CustomerEntity entity){
        var view=customerConverter.toProfile(entity);
        if(view==null||demandRevisions==null||!"CUSTOMER".equalsIgnoreCase(entity.getProfileType()))return view;
        var baseline=demandRevisions.published(entity.getId());
        return baseline==null?view:view.withDemand(Long.toString(baseline.version()),baseline.snapshot().deepCopy());
    }

    private static CustomerProfileDTO roleProfile(CustomerProfileDTO profile,String roleCode){
        // 显式业主用途不能返回原表偶然存在的买方偏好；旧未指定类型的兼容契约保持。
        if(!"OWNER".equals(roleCode)) return profile;
        return new CustomerProfileDTO(profile.id(),roleCode,profile.name(),profile.mobile(),profile.wechatNo(),profile.gender(),
                null,null,null,null,null,null,null,profile.brokerId(),profile.sourceChannel(),profile.remark());
    }

    @Override
    public List<CustomerProfileDTO> searchProfiles(CustomerQueryRequest request) {
        String operation = ReadAction.PROFILE.requireOperation();
        boolean acrossOwners = ReadAction.PROFILE.acrossOwners(operation);
        if (request == null) request = new CustomerQueryRequest(null, null, null, null, null, null);
        String selectedRole="OWNER".equalsIgnoreCase(request.profileType())?"OWNER":request.profileType();
        return customerDomainService.searchProfiles(request, acrossOwners ? null : AuthzRequestScope.actorId(),
                acrossOwners ? null : AuthzRequestScope.businessIdentity("BROKER")).stream()
                .filter(c->caseFence==null || caseFence.visibleProfile(c.getId(),c.getOwnerUserId(),c.getBrokerId()))
                .map(c -> {
                    ReadAction.PROFILE.requireAccess(c, operation, customerDomainService);
                    customerDomainService.requireCurrentProfileRoleRead(c, operation,
                            acrossOwners ? ReadAction.PROFILE.all : null);
                    return roleProfile(profileView(c),selectedRole);
                })
                .toList();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CustomerFollowRecordResponse addFollowRecord(Long customerId, CustomerFollowRecordRequest request) {
        requireCustomer(customerId, "customer.follow.write.own", "customer.follow.write.all");
        if (!FollowTypeEnum.contains(request.followType())) {
            throw new IllegalArgumentException("跟进方式不合法: " + request.followType());
        }
        CustomerFollowRecordEntity entity = new CustomerFollowRecordEntity();
        entity.setCustomerId(customerId);
        long brokerId = com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity();
        entity.setOwnerUserId(com.bkanent.common.authz.AuthzRequestScope.actorId());
        if (request.brokerId() != null && request.brokerId() != brokerId) deny();
        // 档案归属已按 UCID 优先验证；本条跟进只记录实际操作人的当前经纪人映射。
        entity.setBrokerId(brokerId);
        entity.setFollowType(request.followType().toUpperCase());
        entity.setContent(request.content());
        entity.setResultTag(request.resultTag());
        entity.setNextFollowTime(request.nextFollowTime());
        entity.setInquiryId(requireInquiryLink(customerId, request.inquiryId()));
        followRecordDomainService.save(entity);
        log.info("新增客户跟进记录成功，customerId={}，followId={}", customerId, entity.getId());
        return customerConverter.toFollowResponse(entity);
    }

    @Override
    public List<CustomerFollowRecordResponse> listFollowRecords(Long customerId) {
        requireReadableCustomer(customerId, ReadAction.FOLLOW);
        return readFollowRecords(customerId);
    }

    private List<CustomerFollowRecordResponse> readFollowRecords(Long customerId) {
        return followRecordDomainService.listByCustomerId(customerId).stream()
                .map(customerConverter::toFollowResponse)
                .toList();
    }

    @Override
    public long requireWorkflowMatchBuyer(Long customerId) {
        return workflowMatchProfile(customerId).roleVersion();
    }

    @Override
    public WorkflowMatchProfile workflowMatchProfile(Long customerId) {
        var lease=com.bkanent.common.a2a.A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String operation=lease.requireDelegatedOperation();
        if(!"customer.match.own".equals(operation)&&!"customer.match.all".equals(operation))deny();
        if(customerId==null||customerId<=0)throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        CustomerEntity buyer;
        try { buyer=loadCustomer(customerId); }
        catch(IllegalArgumentException absent){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
        long roleVersion=customerDomainService.requireWorkflowMatchRole(buyer);
        var formal=demandRevisions==null?null:demandRevisions.publishedForMatching(buyer.getId());
        return new WorkflowMatchProfile(roleVersion,buyer.getPreferredArea(),buyer.getPreferredLayout(),
                buyer.getBudgetMin(),buyer.getBudgetMax(),formal==null?null:formal.snapshot());
    }

    @Override
    public long requireMemoryMatchRole(Long customerId,com.bkanent.common.authz.AuthorizationContext context){
        CustomerEntity buyer;
        try{buyer=loadCustomer(customerId);}catch(IllegalArgumentException absent){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
        return customerDomainService.requireMemoryMatchRole(buyer,context);
    }

    @Override
    public long requireMatchRecordRole(Long customerId) {
        AuthzRequestScope.requireCurrent();
        String operation=ReadAction.MATCH.requireOperation();
        CustomerEntity buyer;
        try { buyer=loadCustomer(customerId); }
        catch(IllegalArgumentException absent){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
        return customerDomainService.requireRecordMatchRole(buyer,operation,
                ReadAction.MATCH.acrossOwners(operation)?ReadAction.MATCH.all:null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public long requireDemandFinalizeRole(Long customerId) {
        // 原业务档案/HR围栏的锁必须覆盖同一落档事务，不能由匹配读取权替代写权限。
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var lease=com.bkanent.common.a2a.A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String operation=lease.requireDelegatedOperation();
        if(!"customer.update.own".equals(operation)&&!"customer.update.all".equals(operation))deny();
        CustomerEntity buyer;
        try{buyer=loadCustomer(customerId,true);}
        catch(IllegalArgumentException absent){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
        return customerDomainService.requireWorkflowDemandWriteRole(buyer);
    }

    @Override
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public long requireDemandFinalizeHttpRole(Long customerId) {
        // 仅当前真实原源同时有档案写及买方匹配读权限才可查看结束冲突；不能因原作者扩大权限。
        requireCustomer(customerId,"customer.update.own","customer.update.all",true);
        return requireMatchRecordRole(customerId);
    }

    @Override
    public List<CustomerMatchResponse> matchListings(Long customerId) {
        // Resource ownership and the exact match operation are checked before external listing lookup.
        CustomerEntity customer = requireReadableCustomer(customerId, ReadAction.MATCH);
        var user = listingReadClient.authenticate();
        if (!StringUtils.hasText(customer.getPreferredArea()) && !StringUtils.hasText(customer.getPreferredLayout())) {
            return List.of();
        }

        String keyword = StringUtils.hasText(customer.getPreferredArea())
                ? customer.getPreferredArea()
                : customer.getPreferredLayout();

        List<ListingDTO> listings = listingReadClient.search(keyword, user);

        List<CustomerMatchResponse> matches = new ArrayList<>();
        for (ListingDTO listing : listings) {
            int score = calculateMatchScore(customer, listing);
            if (score >= 50) {
                matches.add(new CustomerMatchResponse(
                        customerId,
                        listing,
                        buildMatchReason(customer, listing),
                        score
                ));
            }
        }

        return matches.stream()
                .sorted(Comparator.comparing(CustomerMatchResponse::matchScore).reversed())
                .limit(10)
                .toList();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OwnerEntrustResponse saveEntrust(Long customerId, OwnerEntrustUpsertRequest request) {
        // 同一客户锁串行化创建、精确重放、更新和绑定；HR 已有写围栏仍在同一事务内。
        CustomerEntity customer = requireCustomer(customerId, ListingOwnerEntrustCheck.OWN,
                ListingOwnerEntrustCheck.ALL, true);
        if (!CustomerProfileTypeEnum.OWNER.name().equalsIgnoreCase(customer.getProfileType())) deny();
        if (request == null || request.entrustId() != null && request.entrustId() <= 0
                || request.listingId() != null && request.listingId() <= 0)
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        if (request.entrustId() == null && request.listingId() != null) deny();

        OwnerEntrustRecordEntity entity = request.entrustId() == null ? null : ownerEntrustRecordDomainService.getOne(
                new LambdaQueryWrapper<OwnerEntrustRecordEntity>().eq(OwnerEntrustRecordEntity::getId, request.entrustId())
                        .eq(OwnerEntrustRecordEntity::getCustomerId, customerId).last("FOR UPDATE"));
        if (request.entrustId() != null && entity == null) deny();

        if (request.listingId() != null) {
            if (request.contractNo() != null || request.entrustStartDate() != null || request.entrustEndDate() != null
                    || request.reminderDays() != null || request.status() != null || request.remark() != null)
                throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            if (entity.getListingId() != null) {
                // 原绑定回执只读；从不解除、替换或重新使用这条委托。
                if (!entity.getListingId().equals(request.listingId())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                return customerConverter.toEntrustResponse(entity);
            }
            if (customer.getOwnerUserId() == null || customer.getOwnerUserId() <= 0) deny();
            if (entrustListings == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            entrustListings.requireOwnerEntrust(customerId, customer.getOwnerUserId(), entity.getId(), request.listingId());
            AuthzRequestScope.requireCurrent();
            boolean bound = ownerEntrustRecordDomainService.update(new LambdaUpdateWrapper<OwnerEntrustRecordEntity>()
                    .eq(OwnerEntrustRecordEntity::getId, entity.getId()).eq(OwnerEntrustRecordEntity::getCustomerId, customerId)
                    .isNull(OwnerEntrustRecordEntity::getListingId).set(OwnerEntrustRecordEntity::getListingId, request.listingId()));
            if (!bound) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            entity.setListingId(request.listingId());
            return customerConverter.toEntrustResponse(entity);
        }

        if (!StringUtils.hasText(request.contractNo()) || request.contractNo().length() > 64
                || !EntrustStatusEnum.contains(request.status())
                || request.remark() != null && request.remark().length() > 255
                || request.reminderDays() != null && request.reminderDays() < 0
                || request.entrustStartDate() != null && request.entrustEndDate() != null
                    && request.entrustEndDate().isBefore(request.entrustStartDate()))
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        String status = request.status().toUpperCase(java.util.Locale.ROOT);
        var matching = ownerEntrustRecordDomainService.list(new LambdaQueryWrapper<OwnerEntrustRecordEntity>()
                .eq(OwnerEntrustRecordEntity::getCustomerId, customerId)
                .eq(OwnerEntrustRecordEntity::getContractNo, request.contractNo()).last("LIMIT 2 FOR UPDATE"));
        if (entity == null && !matching.isEmpty()) {
            // 未指定委托号永远不能改历史；只有唯一、原文完全相同的重试返回原记录。
            if (matching.size() == 1 && sameEntrust(matching.get(0), request, status))
                return customerConverter.toEntrustResponse(matching.get(0));
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (entity != null && !Objects.equals(entity.getContractNo(), request.contractNo())
                && matching.stream().anyMatch(row -> !row.getId().equals(request.entrustId())))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        final boolean created = entity == null;
        if (created) {
            entity = new OwnerEntrustRecordEntity();
            entity.setCustomerId(customerId);
        } else if (sameEntrust(entity, request, status)) {
            return customerConverter.toEntrustResponse(entity);
        }
        entity.setContractNo(request.contractNo());
        entity.setEntrustStartDate(request.entrustStartDate());
        entity.setEntrustEndDate(request.entrustEndDate());
        entity.setReminderDays(request.reminderDays());
        entity.setStatus(status);
        entity.setRemark(request.remark());
        if (created) {
            if (!ownerEntrustRecordDomainService.save(entity))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        } else if (!ownerEntrustRecordDomainService.update(new LambdaUpdateWrapper<OwnerEntrustRecordEntity>()
                .eq(OwnerEntrustRecordEntity::getId, entity.getId()).eq(OwnerEntrustRecordEntity::getCustomerId, customerId)
                .set(OwnerEntrustRecordEntity::getContractNo, request.contractNo())
                .set(OwnerEntrustRecordEntity::getEntrustStartDate, request.entrustStartDate())
                .set(OwnerEntrustRecordEntity::getEntrustEndDate, request.entrustEndDate())
                .set(OwnerEntrustRecordEntity::getReminderDays, request.reminderDays())
                .set(OwnerEntrustRecordEntity::getStatus, status).set(OwnerEntrustRecordEntity::getRemark, request.remark()))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        log.info("保存业主委托记录成功，customerId={}，entrustId={}", customerId, entity.getId());
        return customerConverter.toEntrustResponse(entity);
    }

    private static boolean sameEntrust(OwnerEntrustRecordEntity previous, OwnerEntrustUpsertRequest request, String status) {
        return Objects.equals(previous.getContractNo(), request.contractNo())
                && Objects.equals(previous.getEntrustStartDate(), request.entrustStartDate())
                && Objects.equals(previous.getEntrustEndDate(), request.entrustEndDate())
                && Objects.equals(previous.getReminderDays(), request.reminderDays())
                && Objects.equals(previous.getStatus(), status) && Objects.equals(previous.getRemark(), request.remark());
    }

    @Override
    public List<OwnerEntrustResponse> listEntrusts(Long customerId) {
        requireReadableCustomer(customerId, ReadAction.ENTRUST);
        return readEntrusts(customerId);
    }

    private List<OwnerEntrustResponse> readEntrusts(Long customerId) {
        return ownerEntrustRecordDomainService.listByCustomerId(customerId).stream()
                .map(customerConverter::toEntrustResponse)
                .toList();
    }

    @Override
    public List<OwnerEntrustResponse> listExpiringEntrusts(int days) {
        requireAdminOperation("customer.entrust.expiring.read");
        return ownerEntrustRecordDomainService.listExpiringWithinDays(days).stream()
                .map(customerConverter::toEntrustResponse)
                .toList();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CustomerFavoriteResponse addFavorite(Long customerId, CustomerFavoriteRequest request) {
        requireCustomer(customerId, "customer.favorite.write.own", "customer.favorite.write.all");
        CustomerFavoriteListingEntity existing = favoriteListingDomainService.getOne(
                new LambdaQueryWrapper<CustomerFavoriteListingEntity>()
                        .eq(CustomerFavoriteListingEntity::getCustomerId, customerId)
                        .eq(CustomerFavoriteListingEntity::getListingId, request.listingId())
                        .last("limit 1")
        );
        if (existing != null) {
            existing.setFavoriteSource(request.favoriteSource());
            existing.setRemark(request.remark());
            favoriteListingDomainService.updateById(existing);
            log.info("更新客户收藏房源成功，customerId={}，listingId={}", customerId, request.listingId());
            return customerConverter.toFavoriteResponse(existing);
        }

        CustomerFavoriteListingEntity entity = new CustomerFavoriteListingEntity();
        entity.setCustomerId(customerId);
        entity.setListingId(request.listingId());
        entity.setFavoriteSource(request.favoriteSource());
        entity.setRemark(request.remark());
        favoriteListingDomainService.save(entity);
        log.info("新增客户收藏房源成功，customerId={}，listingId={}", customerId, request.listingId());
        return customerConverter.toFavoriteResponse(entity);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void removeFavorite(Long customerId, Long listingId) {
        requireCustomer(customerId, "customer.favorite.write.own", "customer.favorite.write.all");
        favoriteListingDomainService.remove(new LambdaQueryWrapper<CustomerFavoriteListingEntity>()
                .eq(CustomerFavoriteListingEntity::getCustomerId, customerId)
                .eq(CustomerFavoriteListingEntity::getListingId, listingId));
        log.info("取消客户收藏房源成功，customerId={}，listingId={}", customerId, listingId);
    }

    @Override
    public List<CustomerFavoriteResponse> listFavorites(Long customerId) {
        requireReadableCustomer(customerId, ReadAction.FAVORITE);
        return readFavorites(customerId);
    }

    private List<CustomerFavoriteResponse> readFavorites(Long customerId) {
        return favoriteListingDomainService.listByCustomerId(customerId).stream()
                .map(customerConverter::toFavoriteResponse)
                .toList();
    }

    /**
     * 跟进记录可选关联咨询：咨询必须存在且属于同一客户，跨客户拒绝；
     * 历史 inquiryId 为 NULL 时不做推断。
     */
    private Long requireInquiryLink(Long customerId, Long inquiryId) {
        if (inquiryId == null) {
            return null;
        }
        CustomerListingInquiryEntity inquiry = inquiryDomainService.getById(inquiryId);
        if (inquiry == null) {
            throw new IllegalArgumentException("咨询不存在: " + inquiryId);
        }
        if (!customerId.equals(inquiry.getCustomerId())) {
            throw new IllegalArgumentException("跟进记录不能关联其他客户的咨询");
        }
        return inquiryId;
    }

    private void validateProfileRequest(CustomerUpsertRequest request) {
        if (!CustomerProfileTypeEnum.contains(request.profileType())) {
            throw new IllegalArgumentException("档案类型不合法: " + request.profileType());
        }
        if (!StringUtils.hasText(request.name())) {
            throw new IllegalArgumentException("姓名不能为空");
        }
        if (!StringUtils.hasText(request.mobile())) {
            throw new IllegalArgumentException("手机号不能为空");
        }
    }

    private void applyProfile(CustomerEntity entity, CustomerUpsertRequest request) {
        entity.setProfileType(request.profileType().toUpperCase());
        entity.setName(request.name());
        entity.setMobile(request.mobile());
        entity.setWechatNo(request.wechatNo());
        entity.setGender(request.gender());
        entity.setIntention(request.intention());
        entity.setPreferredArea(request.preferredArea());
        entity.setPreferredLayout(request.preferredLayout());
        entity.setBudgetMin(request.budgetMin());
        entity.setBudgetMax(request.budgetMax());
        entity.setPreferredAreaMin(request.preferredAreaMin());
        entity.setPreferredAreaMax(request.preferredAreaMax());
        entity.setSourceChannel(request.sourceChannel());
        entity.setRemark(request.remark());
    }

    private CustomerEntity requireCustomer(Long customerId, String ownOperation, String businessWideOperation) {
        return requireCustomer(customerId, ownOperation, businessWideOperation, false);
    }

    private CustomerEntity requireCustomer(Long customerId, String ownOperation, String businessWideOperation,
                                           boolean lockCustomer) {
        com.bkanent.common.authz.AuthzRequestScope.requireCurrent();
        boolean businessWide = com.bkanent.common.authz.AuthzRequestScope.hasOperation(businessWideOperation);
        if (businessWide) {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(businessWideOperation);
        } else {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(ownOperation);
        }
        CustomerEntity customer = loadCustomer(customerId, lockCustomer);
        com.bkanent.common.authz.AuthzRequestScope.requireUserOrLegacyBrokerOwnership(
                customer.getOwnerUserId(), customer.getBrokerId(), ownOperation, businessWideOperation);
        return customer;
    }

    private CustomerEntity loadCustomer(Long customerId) {
        return loadCustomer(customerId, false);
    }

    private CustomerEntity loadCustomer(Long customerId, boolean lockCustomer) {
        boolean lock=(lockCustomer || caseFence!=null) && org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                && !org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly();
        CustomerEntity customer = lock ? customerDomainService.getOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CustomerEntity>()
                    .eq(CustomerEntity::getId,customerId).last("FOR UPDATE")) : customerDomainService.getById(customerId);
        if (customer == null) {
            throw new IllegalArgumentException("客户档案不存在: " + customerId);
        }
        if (caseFence!=null) {
            if (lock) caseFence.requireProfileWrite(customer.getId(),customer.getOwnerUserId(),customer.getBrokerId());
            else caseFence.profile(customer.getId(),customer.getOwnerUserId(),customer.getBrokerId());
        }
        return customer;
    }

    private CustomerEntity requireReadableCustomer(Long customerId, ReadAction action) {
        String operation = action.requireOperation();
        CustomerEntity customer = loadCustomer(customerId);
        action.requireAccess(customer, operation, customerDomainService);
        if (action == ReadAction.PROFILE || action == ReadAction.MATCH)
            customerDomainService.requireCurrentProfileRoleRead(customer, operation,
                    action.acrossOwners(operation) ? action.all : null);
        return customer;
    }

    /** 档案和匹配读取各按本项明确有效权限；其他业务读取仍维持其当前独立边界。 */
    private enum ReadAction {
        PROFILE("customer.read", "customer.read.all"),
        MATCH("customer.match.own", "customer.match.all"),
        FOLLOW("customer.follow.read.own", "customer.follow.read.all"),
        ENTRUST("customer.entrust.read.own", "customer.entrust.read.all"),
        FAVORITE("customer.favorite.read.own", "customer.favorite.read.all");

        private final String own;
        private final String all;

        ReadAction(String own, String all) {
            this.own = own;
            this.all = all;
        }

        String requireOperation() {
            if (AuthzRequestScope.hasOperation(all)) return all;
            AuthzRequestScope.requireOperation(own);
            return own;
        }

        boolean acrossOwners(String operation) {
            return all.equals(operation);
        }

        void requireAccess(CustomerEntity customer, String operation, CustomerDomainService profiles) {
            AuthzRequestScope.requireUserOrLegacyBrokerOwnership(customer.getOwnerUserId(), customer.getBrokerId(),
                    operation, acrossOwners(operation) ? all : null);
            // 专项全读不替代同公司来源和当前经办核验。
            if (this != PROFILE && this != MATCH && acrossOwners(operation)) profiles.requireCurrentProfileRoleRead(customer, operation, all);
        }

        boolean permits(CustomerEntity customer, CustomerDomainService profiles) {
            try {
                requireAccess(customer, requireOperation(), profiles);
                return true;
            } catch (AuthzException failure) {
                if (failure.code() != AuthzErrorCode.PERMISSION_DENIED) throw failure;
                return false;
            }
        }
    }

    private void requireOperation(String ownOperation, String businessWideOperation) {
        if (businessWideOperation != null
                && com.bkanent.common.authz.AuthzRequestScope.hasOperation(businessWideOperation)) {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(
                    businessWideOperation == null ? ownOperation : businessWideOperation);
        } else {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(ownOperation);
        }
    }

    private void requireAdminOperation(String operation) {
        com.bkanent.common.authz.AuthzRequestScope.requireOperation(operation);
    }

    private void requireSubmittedBroker(Long submittedBrokerId, long trustedBrokerId) {
        if (submittedBrokerId != null && submittedBrokerId != trustedBrokerId) deny();
    }

    private static void deny() {
        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
    }

    private int calculateMatchScore(CustomerEntity customer, ListingDTO listing) {
        int score = 0;
        if (StringUtils.hasText(customer.getPreferredArea())
                && listing.address() != null
                && listing.address().contains(customer.getPreferredArea())) {
            score += 40;
        }
        if (StringUtils.hasText(customer.getPreferredLayout())
                && listing.layout() != null
                && listing.layout().equalsIgnoreCase(customer.getPreferredLayout())) {
            score += 30;
        }
        if (customer.getBudgetMin() != null && customer.getBudgetMax() != null && listing.totalPrice() != null
                && listing.totalPrice().compareTo(customer.getBudgetMin()) >= 0
                && listing.totalPrice().compareTo(customer.getBudgetMax()) <= 0) {
            score += 30;
        }
        return score;
    }

    private String buildMatchReason(CustomerEntity customer, ListingDTO listing) {
        List<String> reasons = new ArrayList<>();
        if (StringUtils.hasText(customer.getPreferredArea())
                && listing.address() != null
                && listing.address().contains(customer.getPreferredArea())) {
            reasons.add("区域匹配");
        }
        if (StringUtils.hasText(customer.getPreferredLayout())
                && listing.layout() != null
                && listing.layout().equalsIgnoreCase(customer.getPreferredLayout())) {
            reasons.add("户型匹配");
        }
        if (customer.getBudgetMin() != null && customer.getBudgetMax() != null && listing.totalPrice() != null
                && listing.totalPrice().compareTo(customer.getBudgetMin()) >= 0
                && listing.totalPrice().compareTo(customer.getBudgetMax()) <= 0) {
            reasons.add("预算匹配");
        }
        return reasons.isEmpty() ? "基础条件相近" : String.join("、", reasons);
    }
}
