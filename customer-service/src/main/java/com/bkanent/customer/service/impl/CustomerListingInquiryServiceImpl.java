package com.bkanent.customer.service.impl;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rpc.ListingComparisonReportVerifyResponse;
import com.bkanent.common.rpc.ListingInquiryVerifyResponse;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.entity.CustomerInquiryComparisonEntity;
import com.bkanent.customer.entity.CustomerListingInquiryEntity;
import com.bkanent.customer.enums.CustomerProfileTypeEnum;
import com.bkanent.customer.enums.InquiryStatusEnum;
import com.bkanent.customer.enums.InquiryValidationStateEnum;
import com.bkanent.customer.model.CustomerInquiryComparisonView;
import com.bkanent.customer.model.CustomerInquiryCreateRequest;
import com.bkanent.customer.model.CustomerInquiryResponse;
import com.bkanent.customer.service.CustomerDomainService;
import com.bkanent.customer.service.CustomerInquiryCommandReceiptStore;
import com.bkanent.customer.service.CustomerInquiryComparisonDomainService;
import com.bkanent.customer.service.CustomerListingInquiryDomainService;
import com.bkanent.customer.service.CustomerListingInquiryService;
import com.bkanent.customer.service.ListingComparisonReportVerifyClient;
import com.bkanent.customer.service.ListingInquiryVerifyClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 买方房源咨询管理服务实现。
 *
 * <p>设计要点（implement-internal-listing-business 决策 4）：
 * 创建路径同步验证房源并落 CONFIRMED；跨服务校验与本地提交之间的状态变化窗口
 * 由提交后复查（recheckAfterCreate）以 NEEDS_RECHECK 补偿状态保留而非谎报已确认；
 * 依赖不可用一律失败关闭。幂等回执与咨询同事务，唯一键串行化并发重试。
 *
 * <p>咨询-对比报告关联（add-consultation-comparison-cards 决策 2/3）：
 * 关联单向轻量，客户域只存 reportId 与元数据；attach 时经签名上下文核验一次
 * 报告归属（owner=当前经纪人），核验失败或依赖异常拒绝且不落库；读取咨询只带出
 * 关联清单，不重复跨域核验，也不缓存报告内容。
 */
@Service
public class CustomerListingInquiryServiceImpl implements CustomerListingInquiryService {

    private static final Logger log = LoggerFactory.getLogger(CustomerListingInquiryServiceImpl.class);

    /**
     * 对比报告 ID 格式：32 位十六进制（与 listing 域报告存储一致）。
     */
    private static final Pattern REPORT_ID_PATTERN = Pattern.compile("[0-9a-f]{32}");

    private final CustomerDomainService customerDomainService;
    private final CustomerListingInquiryDomainService inquiryDomainService;
    private final CustomerInquiryCommandReceiptStore receiptStore;
    private final ListingInquiryVerifyClient listingInquiryVerifyClient;
    private final com.bkanent.customer.service.CustomerInquiryVerificationStore verificationStore;
    private final CustomerInquiryComparisonDomainService comparisonDomainService;
    private final ListingComparisonReportVerifyClient comparisonReportVerifyClient;

    public CustomerListingInquiryServiceImpl(CustomerDomainService customerDomainService,
                                             CustomerListingInquiryDomainService inquiryDomainService,
                                             CustomerInquiryCommandReceiptStore receiptStore,
                                             ListingInquiryVerifyClient listingInquiryVerifyClient,
                                             CustomerInquiryComparisonDomainService comparisonDomainService,
                                             ListingComparisonReportVerifyClient comparisonReportVerifyClient,
                                             com.bkanent.customer.service.CustomerInquiryVerificationStore verificationStore) {
        this.customerDomainService = customerDomainService;
        this.inquiryDomainService = inquiryDomainService;
        this.receiptStore = receiptStore;
        this.listingInquiryVerifyClient = listingInquiryVerifyClient;
        this.comparisonDomainService = comparisonDomainService;
        this.comparisonReportVerifyClient = comparisonReportVerifyClient;
        this.verificationStore = verificationStore;
    }

    private com.bkanent.customer.service.CustomerHrCaseBusinessFence caseFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCaseFence(com.bkanent.customer.service.CustomerHrCaseBusinessFence fence) { this.caseFence=fence; }

    private com.bkanent.customer.service.CustomerInquiryDayStoreProvenance dayStoreOrigin;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setInquiryDayStoreOrigin(com.bkanent.customer.service.CustomerInquiryDayStoreProvenance source) {
        this.dayStoreOrigin=source;
    }

    private com.bkanent.customer.service.CustomerInquiryStatusOrigin statusOrigin;
    private com.bkanent.customer.service.BuyerProjectAttributionStore buyerProjects;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindBuyerProjects(com.bkanent.customer.service.BuyerProjectAttributionStore actual){this.buyerProjects=actual;}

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

    @org.springframework.beans.factory.annotation.Autowired
    public void setStatusOrigin(com.bkanent.customer.service.CustomerInquiryStatusOrigin source) {
        this.statusOrigin = source;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CustomerInquiryResponse createInquiry(Long customerId, CustomerInquiryCreateRequest request) {
        requireCreateRequest(request);
        if(caseFence!=null)caseFence.lockNativeAdmission(); // 准入次序先人后档案，与真实 PREPARE 一致。
        CustomerEntity customer = requireCustomer(customerId, "customer.inquiry.write.own", "customer.inquiry.write.all");
        long brokerId = AuthzRequestScope.requireBrokerIdentity();
        long actorId = AuthzRequestScope.actorId();
        byte[] requestHash = receiptStore.requestHash(customerId, request);
        if (StringUtils.hasText(request.requestId())) {
            var existing = receiptStore.find(actorId, CustomerInquiryCommandReceiptStore.CREATE_OPERATION,
                    request.requestId());
            if (existing.isPresent()) {
                if (!MessageDigest.isEqual(existing.get().requestHash(), requestHash)) {
                    // 与并发锁内同键冲突保持同一业务状态，且不重新验证或写入。
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                }
                CustomerListingInquiryEntity original = inquiryDomainService.getById(existing.get().inquiryId());
                if (original == null) {
                    throw new IllegalArgumentException("原始咨询记录不存在: " + existing.get().inquiryId());
                }
                return createReceipt(original,request,"REUSED".equals(existing.get().status()));
            }
        }
        // A receipt replays a historical write, while a new inquiry requires present buyer eligibility.
        if (!CustomerProfileTypeEnum.CUSTOMER.name().equalsIgnoreCase(customer.getProfileType())) {
            throw new IllegalArgumentException("房源咨询仅支持买方档案");
        }
        ListingInquiryVerifyResponse verified = listingInquiryVerifyClient.verify(request.listingId());
        if (verified == null || !ListingInquiryVerifyResponse.ACCESSIBLE.equals(verified.result())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if(Boolean.TRUE.equals(request.reuseVerifiedProject())){
            // 签约流程仍由本人已授权的 Customer 入口形成真实咨询，不借卖方或签约服务代操作。
            if(buyerProjects==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            Long reused=buyerProjects.reuseOwnProjectInquiry(customerId,verified);
            var concurrent=receiptStore.findForUpdate(actorId,CustomerInquiryCommandReceiptStore.CREATE_OPERATION,request.requestId());
            if(concurrent.isPresent()){
                var original=concurrent.get();
                if(!MessageDigest.isEqual(original.requestHash(),requestHash))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                var prior=inquiryDomainService.getById(original.inquiryId());
                if(prior==null)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                return createReceipt(prior,request,"REUSED".equals(original.status()));
            }
            if(reused!=null){
                var prior=inquiryDomainService.getById(reused);
                if(prior==null||!Long.valueOf(customerId).equals(prior.getCustomerId())||
                    !Long.valueOf(actorId).equals(prior.getOwnerUserId())||!Long.valueOf(brokerId).equals(prior.getBrokerId()))
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                if(caseFence!=null)caseFence.inquiry(prior.getId(),prior.getOwnerUserId(),prior.getBrokerId());
                // 复用是本次完成回执，不是再次咨询或首次归属；原创建回执及原记录不改。
                receiptStore.insert(actorId,CustomerInquiryCommandReceiptStore.CREATE_OPERATION,request.requestId(),requestHash,reused,"REUSED");
                AuthzRequestScope.requireOperation("customer.inquiry.write.own");
                return createReceipt(prior,request,true);
            }
        }
        var dayStore=dayStoreOrigin;
        com.bkanent.common.authz.CustomerInquiryDayStoreReceipt.Target target=null;
        com.bkanent.customer.service.CustomerInquiryDayStoreProvenance.Prepared dayProof=null;
        if (dayStore!=null && Long.valueOf(actorId).equals(customer.getOwnerUserId())
                && Long.valueOf(brokerId).equals(customer.getBrokerId())
                && AuthzRequestScope.hasOperation(com.bkanent.common.authz.CustomerInquiryDayStoreReceipt.OPERATION)) {
            // 不是管理员替别人建立的档案，原记录重放已在上面返回，不补任何历史来源。
            if (!request.listingId().equals(verified.listingId())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            target=new com.bkanent.common.authz.CustomerInquiryDayStoreReceipt.Target(customerId,request.listingId(),
                    verified.listingVersion(),java.util.HexFormat.of().formatHex(requestHash));
            dayProof=dayStore.prepare(target);
            dayStore.requireOwnerUnderLock(customerId,actorId,brokerId);
            var concurrent=receiptStore.findForUpdate(actorId,CustomerInquiryCommandReceiptStore.CREATE_OPERATION,request.requestId());
            if (concurrent.isPresent()) {
                if (!MessageDigest.isEqual(concurrent.get().requestHash(),requestHash)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                var persisted=inquiryDomainService.getById(concurrent.get().inquiryId());
                if (persisted==null) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                return createReceipt(persisted,request,"REUSED".equals(concurrent.get().status()));
            }
        }
        if(caseFence!=null)caseFence.checkInquiryAdmission(customerId);
        CustomerListingInquiryEntity entity = new CustomerListingInquiryEntity();
        entity.setCustomerId(customerId);
        entity.setListingId(request.listingId());
        entity.setBrokerId(brokerId);
        entity.setOwnerUserId(actorId);
        entity.setInquiryChannel(request.inquiryChannel());
        entity.setInquiryContent(request.inquiryContent());
        entity.setStatus(InquiryStatusEnum.OPEN.name());
        entity.setValidationState(InquiryValidationStateEnum.CONFIRMED.name());
        entity.setCheckedListingVersion(verified.listingVersion());
        entity.setCheckedAt(LocalDateTime.now());
        inquiryDomainService.save(entity);
        receiptStore.insert(actorId, CustomerInquiryCommandReceiptStore.CREATE_OPERATION,
                request.requestId(), requestHash, entity.getId(), "COMPLETED");
        if (dayProof!=null) dayStore.recordInInquiry(dayProof,target,entity.getId(),actorId,brokerId,request.requestId());
        if(buyerProjects!=null) buyerProjects.recordOriginal(entity,
                Long.valueOf(actorId).equals(customer.getOwnerUserId())&&Long.valueOf(brokerId).equals(customer.getBrokerId()),
                dayProof!=null,verified,requestHash);
        if (hrCreationCoverage != null) hrCreationCoverage.inquiry(customerId,entity.getId(),request.requestId(),requestHash);
        log.info("登记买方房源咨询成功，customerId={}，inquiryId={}，listingId={}",
                customerId, entity.getId(), request.listingId());
        CustomerInquiryResponse response = createReceipt(entity,request,false);
        // 管理代录不能伪装成实际客户经办人的核验事件。
        String ownCreateKey = Long.valueOf(actorId).equals(customer.getOwnerUserId())
                && Long.valueOf(brokerId).equals(customer.getBrokerId()) ? request.requestId() : null;
        registerRecheckAfterCreate(entity.getId(), ownCreateKey);
        return response;
    }

    @Override
    public List<CustomerInquiryResponse> listInquiries(Long customerId) {
        var profile=requireCustomer(customerId, "customer.inquiry.read.own", "customer.inquiry.read.all");
        List<CustomerListingInquiryEntity> inquiries = inquiryDomainService.listByCustomer(customerId);
        if (caseFence!=null) {
            boolean handed=caseFence.profile(customerId,profile.getOwnerUserId(),profile.getBrokerId());
            // 转交开放咨询不因此给接手人原人已关闭咨询；原有明确全域权限仍由原入口判断。
            if (handed && !AuthzRequestScope.hasOperation("customer.inquiry.read.all")) {
                inquiries=inquiries.stream().filter(i->java.util.Objects.equals(i.getOwnerUserId(),profile.getOwnerUserId())
                        && java.util.Objects.equals(i.getBrokerId(),profile.getBrokerId())).toList();
            }
            inquiries=inquiries.stream().filter(i->caseFence.visibleInquiry(i.getId(),i.getOwnerUserId(),i.getBrokerId())).toList();
        }
        Map<Long, List<CustomerInquiryComparisonEntity>> comparisonsByInquiry = comparisonDomainService
                .listByInquiryIds(inquiries.stream().map(CustomerListingInquiryEntity::getId).toList())
                .stream()
                .collect(Collectors.groupingBy(CustomerInquiryComparisonEntity::getInquiryId));
        return inquiries.stream()
                .map(inquiry -> toResponse(inquiry,
                        comparisonsByInquiry.getOrDefault(inquiry.getId(), List.of())))
                .toList();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CustomerInquiryResponse updateInquiryStatus(Long inquiryId, String status) {
        if (!InquiryStatusEnum.contains(status)) {
            throw new IllegalArgumentException("咨询状态不合法: " + status);
        }
        CustomerListingInquiryEntity inquiry = inquiryDomainService.getById(inquiryId);
        if (inquiry == null) {
            throw new IllegalArgumentException("咨询不存在: " + inquiryId);
        }
        CustomerEntity customer = requireCustomer(inquiry.getCustomerId(), "customer.inquiry.write.own", "customer.inquiry.write.all");
        AuthzRequestScope.requireUserOrLegacyBrokerOwnership(inquiry.getOwnerUserId(), inquiry.getBrokerId(),
                "customer.inquiry.write.own", "customer.inquiry.write.all");
        var provenance = statusOrigin;
        if (provenance != null) {
            // 与正式实看读取采用同序：先锁客户，再锁咨询，重核持锁的当前责任和准确核验版。
            long customerId = customer.getId();
            customer = customerDomainService.getOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CustomerEntity>()
                    .eq(CustomerEntity::getId, customerId).last("FOR UPDATE"));
            inquiry = inquiryDomainService.getOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CustomerListingInquiryEntity>()
                    .eq(CustomerListingInquiryEntity::getId, inquiryId).last("FOR UPDATE"));
            if (customer == null || inquiry == null || !customer.getId().equals(inquiry.getCustomerId())) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            AuthzRequestScope.requireUserOrLegacyBrokerOwnership(customer.getOwnerUserId(), customer.getBrokerId(),
                    "customer.inquiry.write.own", "customer.inquiry.write.all");
            AuthzRequestScope.requireUserOrLegacyBrokerOwnership(inquiry.getOwnerUserId(), inquiry.getBrokerId(),
                    "customer.inquiry.write.own", "customer.inquiry.write.all");
        }
        if (caseFence!=null) caseFence.requireInquiryWrite(inquiry.getId(),inquiry.getOwnerUserId(),inquiry.getBrokerId());
        String target = status.toUpperCase();
        String before = inquiry.getStatus();
        requireTransition(before, target);
        inquiry.setStatus(target);
        if (!inquiryDomainService.updateById(inquiry) && provenance != null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (provenance != null) provenance.record(customer, inquiry, before);
        if (hrLifecycleCoverage!=null && "CLOSED".equals(target)) hrLifecycleCoverage.inquiryClosed(inquiryId,before);
        log.info("更新咨询业务状态成功，inquiryId={}，status={}", inquiryId, target);
        return toResponse(inquiry);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CustomerInquiryComparisonView attachComparisonReport(Long inquiryId, String reportId) {
        if (inquiryId == null || inquiryId <= 0) {
            throw new IllegalArgumentException("咨询 ID 不合法: " + inquiryId);
        }
        if (reportId == null || !REPORT_ID_PATTERN.matcher(reportId).matches()) {
            throw new IllegalArgumentException("对比报告 ID 不合法: " + reportId);
        }
        CustomerListingInquiryEntity inquiry = inquiryDomainService.getById(inquiryId);
        if (inquiry == null) {
            throw new IllegalArgumentException("咨询不存在: " + inquiryId);
        }
        requireCustomer(inquiry.getCustomerId(), "customer.inquiry.write.own", "customer.inquiry.write.all");
        if (caseFence!=null) {
            AuthzRequestScope.requireUserOrLegacyBrokerOwnership(inquiry.getOwnerUserId(),inquiry.getBrokerId(),
                    "customer.inquiry.write.own","customer.inquiry.write.all");
            caseFence.requireInquiryWrite(inquiry.getId(),inquiry.getOwnerUserId(),inquiry.getBrokerId());
        }
        ListingComparisonReportVerifyResponse verified = comparisonReportVerifyClient.verify(reportId);
        if (verified == null || !ListingComparisonReportVerifyResponse.ACCESSIBLE.equals(verified.result())) {
            throw new IllegalArgumentException("对比报告不可关联: " + reportId);
        }
        Optional<CustomerInquiryComparisonEntity> existing = comparisonDomainService.find(inquiryId, reportId);
        if (existing.isPresent()) {
            return toView(existing.get());
        }
        long actorId = AuthzRequestScope.actorId();
        try {
            CustomerInquiryComparisonEntity created = comparisonDomainService.insert(inquiryId, reportId, actorId);
            log.info("咨询关联对比报告成功，inquiryId={}，reportId={}，createdBy={}",
                    inquiryId, reportId, actorId);
            return toView(created);
        } catch (DuplicateKeyException concurrentDuplicate) {
            // 并发重复关联由唯一键 uk_customer_inquiry_comparison 兜底，按幂等语义返回既有关联。
            return toView(comparisonDomainService.find(inquiryId, reportId)
                    .orElseThrow(() -> concurrentDuplicate));
        }
    }

    @Override
    public void recheckAfterCreate(Long inquiryId) {
        if (inquiryId != null && inquiryId > 0) recheck(inquiryId, true, null);
    }

    @Override
    public int recheckInquiries() {
        int updated = 0;
        for (var item : inquiryDomainService.listByValidationState(InquiryValidationStateEnum.NEEDS_RECHECK.name())) {
            if (recheck(item.getId(), false, null)) updated++;
        }
        return updated;
    }

    private boolean recheck(long inquiryId, boolean afterCreate, String createKey) {
        String confirmed = InquiryValidationStateEnum.CONFIRMED.name();
        String pending = InquiryValidationStateEnum.NEEDS_RECHECK.name();
        var claim = verificationStore.claim(inquiryId, afterCreate ? confirmed : pending);
        if (claim == null) return false;
        ListingInquiryVerifyResponse current;
        try {
            // 现有 Listing 客户端核同一请求签名及房源；远程查验期间不持 Customer 锁。
            current = listingInquiryVerifyClient.verify(claim.listingId());
        } catch (RuntimeException unavailable) {
            log.warn("咨询复查未取得可信结果，不改核验或业务状态 inquiryId={}", inquiryId);
            return false;
        }
        if (current == null) return false;
        boolean accessible = ListingInquiryVerifyResponse.ACCESSIBLE.equals(current.result());
        if (accessible && (!Long.valueOf(claim.listingId()).equals(current.listingId())
                || current.listingVersion() == null || current.listingVersion().isBlank())) return false;
        if (!accessible && !ListingInquiryVerifyResponse.NOT_ACCESSIBLE.equals(current.result())) return false;
        boolean sameVersion = accessible && current.listingVersion().equals(claim.version());
        if (afterCreate && sameVersion) {
            if(buyerProjects!=null && createKey!=null)verificationStore.confirmProject(claim,current,createKey);
            return false;
        }
        // 首次复查只标记需补偿，不把变化后的版本直接当原确认；补偿仍遵循原两步收敛规则。
        var change = afterCreate
                ? new com.bkanent.customer.service.CustomerInquiryVerificationStore.Change(pending, claim.version(), claim.checkedAt())
                : new com.bkanent.customer.service.CustomerInquiryVerificationStore.Change(
                    !accessible ? InquiryValidationStateEnum.REJECTED.name() : sameVersion ? confirmed : pending,
                    !accessible || sameVersion ? claim.version() : current.listingVersion(), LocalDateTime.now());
        if (afterCreate && accessible && createKey != null) {
            return verificationStore.apply(claim, change,
                    new com.bkanent.customer.service.CustomerInquiryVerificationStore.Observation(
                            createKey,current.requestId(),current.status(),current.listingVersion()));
        }
        return verificationStore.apply(claim, change);
    }

    /**
     * 创建事务提交后触发复查；无事务同步时（如单测）直接执行，失败不影响已创建记录。
     */
    private void registerRecheckAfterCreate(Long inquiryId, String createKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            recheck(inquiryId, true, createKey);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    recheck(inquiryId, true, createKey);
                } catch (RuntimeException failure) {
                    log.warn("咨询提交后复查失败，保留当前验证状态 inquiryId={}", inquiryId, failure);
                }
            }
        });
    }

    private void requireCreateRequest(CustomerInquiryCreateRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求不能为空");
        }
        if (request.listingId() == null || request.listingId() <= 0) {
            throw new IllegalArgumentException("房源 ID 不合法");
        }
        if (!StringUtils.hasText(request.requestId()) || request.requestId().length() > 128) {
            throw new IllegalArgumentException("requestId 不能为空且不超过 128 字符");
        }
        if (StringUtils.hasText(request.inquiryChannel()) && request.inquiryChannel().length() > 32) {
            throw new IllegalArgumentException("咨询渠道不能超过 32 字符");
        }
    }

    /**
     * 业务状态机：OPEN→FOLLOWING/CLOSED、FOLLOWING→CLOSED；CLOSED 终态，其余拒绝。
     */
    private void requireTransition(String from, String to) {
        boolean allowed = (InquiryStatusEnum.OPEN.name().equals(from)
                && (InquiryStatusEnum.FOLLOWING.name().equals(to) || InquiryStatusEnum.CLOSED.name().equals(to)))
                || (InquiryStatusEnum.FOLLOWING.name().equals(from)
                && InquiryStatusEnum.CLOSED.name().equals(to));
        if (!allowed) {
            throw new IllegalArgumentException("咨询状态不允许从 " + from + " 变更为 " + to);
        }
    }

    private CustomerEntity requireCustomer(Long customerId, String ownOperation, String businessWideOperation) {
        AuthzRequestScope.requireCurrent();
        boolean businessWide = AuthzRequestScope.hasOperation(businessWideOperation);
        if (businessWide) {
            AuthzRequestScope.requireOperation(businessWideOperation);
        } else {
            AuthzRequestScope.requireOperation(ownOperation);
        }
        boolean lock=caseFence!=null && TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly();
        CustomerEntity customer = lock ? customerDomainService.getOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CustomerEntity>()
                    .eq(CustomerEntity::getId,customerId).last("FOR UPDATE")) : customerDomainService.getById(customerId);
        if (customer == null) {
            throw new IllegalArgumentException("客户档案不存在: " + customerId);
        }
        AuthzRequestScope.requireUserOrLegacyBrokerOwnership(customer.getOwnerUserId(), customer.getBrokerId(),
                ownOperation, businessWideOperation);
        if (caseFence!=null) {
            if (lock) caseFence.requireProfileWrite(customer.getId(),customer.getOwnerUserId(),customer.getBrokerId());
            else caseFence.profile(customer.getId(),customer.getOwnerUserId(),customer.getBrokerId());
        }
        return customer;
    }

    private static void deny() {
        throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    private CustomerInquiryResponse toResponse(CustomerListingInquiryEntity entity) {
        return toResponse(entity, comparisonDomainService.listByInquiry(entity.getId()));
    }

    private CustomerInquiryResponse toResponse(CustomerListingInquiryEntity entity,
                                               List<CustomerInquiryComparisonEntity> comparisons) {
        return toResponse(entity,comparisons,false,null,null);
    }

    private CustomerInquiryResponse createReceipt(CustomerListingInquiryEntity entity,CustomerInquiryCreateRequest request,boolean reused) {
        boolean signing=Boolean.TRUE.equals(request.reuseVerifiedProject());
        return toResponse(entity,comparisonDomainService.listByInquiry(entity.getId()),!reused,signing?reused:null,
                signing?request.listingId():null);
    }

    private CustomerInquiryResponse toResponse(CustomerListingInquiryEntity entity,
                                               List<CustomerInquiryComparisonEntity> comparisons,boolean originalReceipt,Boolean reused,Long requestedListing) {
        return new CustomerInquiryResponse(entity.getId(), entity.getCustomerId(), entity.getListingId(),
                entity.getBrokerId(), entity.getInquiryChannel(), entity.getInquiryContent(),
                entity.getStatus(), entity.getValidationState(), entity.getCheckedListingVersion(),
                entity.getCheckedAt(), comparisons.stream().map(this::toView).toList(),
                buyerProjects==null?com.bkanent.customer.service.BuyerProjectAttributionStore.HISTORICAL:buyerProjects.status(entity.getId(),originalReceipt),reused,requestedListing);
    }

    private CustomerInquiryComparisonView toView(CustomerInquiryComparisonEntity entity) {
        return new CustomerInquiryComparisonView(entity.getReportId(), entity.getCreatedAt());
    }
}
