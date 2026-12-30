package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.authz.*;
import java.util.*;
import java.util.regex.*;
import java.math.BigDecimal;
import org.springframework.http.HttpStatus;

/** 封装现有项目匹配提交；只从本轮明确给出的标准地区/元预算取值，不读其他楼盘档案或猜测旧需求。 */
final class StudioProjectMatchInput {
    static final String GOAL="BUYER_PROJECT_MATCH";
    private static final Pattern EXPLICIT=Pattern.compile("(?:请|帮我)?(?:按以下条件)?(?:为所选楼盘)?(?:匹配房源|推荐房源|推荐并对比房源)[，,:：；;\\s]+(?:行政区编码|地区编码)[：:\\s]*([0-9]{6}(?:[、,/][0-9]{6})*)[，,；;\\s]+预算上限[：:\\s]*([1-9][0-9]{0,13}(?:\\.[0-9]{1,2})?)\\s*(万?元)[。.!！\\s]*");
    static Map<String,Object> prepare(String instruction,List<Map<String,Object>> refs){
        var rel=refs.stream().filter(m->"BUYER_PROJECT_RELATION".equals(m.get("customerRefType"))).toList();
        if(rel.size()!=1||refs.size()!=1)return null;
        var chosen=rel.get(0);if(!"customer-role-reference".equals(chosen.get("sourceSystem"))||!(chosen.get("matchSourceProfileId") instanceof String profile)||!(chosen.get("matchBindingRef") instanceof String binding))throw new StudioException(HttpStatus.FORBIDDEN,"ACTION_NOT_ALLOWED","只有楼盘关系当前经办人可执行匹配");
        var m=EXPLICIT.matcher(instruction.strip());if(!m.matches())return null;
        var region=List.of(m.group(1).split("[、,/]"));if(region.size()>20||new HashSet<>(region).size()!=region.size())return null;
        var price=new BigDecimal(m.group(2));if("万元".equals(m.group(3)))price=price.movePointRight(4);
        String yuan=price.stripTrailingZeros().toPlainString();if(!yuan.matches("[1-9][0-9]{0,13}(?:\\.[0-9]{1,2})?"))return null;
        return Map.of("relationId",chosen.get("id"),"expectedVersion",((String)chosen.get("sourceRevision")).substring(7),"bindingRef",binding,"criteria",Map.of("regionRefs",region,"budgetUpperYuan",yuan));
    }
    static void authorize(String owner){
        var entry=AgentAuthorizationScope.current();if(entry==null)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","请先登录");
        entry.requireActor(owner);var s=entry.session();
        if(s.context().companyId()==null||s.context().businessIdentities().getOrDefault("BROKER",0L)<=0)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        for(var p:List.of(List.of("customer.read.all","customer.read"),List.of("customer.match.all","customer.match.own"),List.of("listing.read.all","listing.read")))
            s.requirePermission(s.context().allowedOperations().contains(p.get(0))?p.get(0):p.get(1));
    }
    static Map<String,Object> scopedCustomer(Map<String,Object> rel){
        // 原匹配 API 需 customerId，但这个来源只限当前关系；不能当作已授权调阅旧档的锚。
        return Map.of("type","customer","id",rel.get("matchSourceProfileId"),"sourceSystem","customer-project-match-only","sourceRevision",rel.get("sourceRevision"));
    }
}
