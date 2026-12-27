package com.bkanent.customer.model;

import com.bkanent.common.model.CustomerProfileDTO;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;

/** 独立人员与明确业务用途的投影，源档 ID 与人员 UUID 不互换。 */
public record CustomerPersonRoleView(String personId,String roleCode,PersonalBase personalBase,List<Source> sources) {
    // 仅返回实际能确认的共同姓名，不以其他经纪私有联系方式填充人员基础信息。
    public record PersonalBase(String name) {}
    public record Personal(String name,String mobile,String wechatNo,String gender) {}
    public record Buyer(String intention,String preferredArea,String preferredLayout,BigDecimal budgetMin,BigDecimal budgetMax,
                        BigDecimal preferredAreaMin,BigDecimal preferredAreaMax,Long brokerId,String sourceChannel,String remark,
                        String demandVersion,com.fasterxml.jackson.databind.JsonNode formalDemand) {}
    public record Owner(Long brokerId,String sourceChannel,String remark) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Source(Long sourceProfileId,Personal personal,Buyer buyer,Owner owner) {}

    public static Source from(CustomerProfileDTO p,String role) {
        if(!role.equalsIgnoreCase(p.profileType())) throw new IllegalArgumentException("不一致的原业务角色");
        Personal base=new Personal(p.name(),p.mobile(),p.wechatNo(),p.gender());
        if("CUSTOMER".equals(role)) {
            return new Source(p.id(),base,new Buyer(p.intention(),p.preferredArea(),p.preferredLayout(),p.budgetMin(),p.budgetMax(),
                    p.preferredAreaMin(),p.preferredAreaMax(),p.brokerId(),p.sourceChannel(),p.remark(),p.demandVersion(),p.formalDemand()),null);
        }
        if("OWNER".equals(role)) return new Source(p.id(),base,null,new Owner(p.brokerId(),p.sourceChannel(),p.remark()));
        throw new IllegalArgumentException("不支持的业务角色");
    }
}
