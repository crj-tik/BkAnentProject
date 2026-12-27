package com.bkanent.customer.a2a;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.List;

/** 结束时只应用原业务账已确认的表达，原未提字段和已提交正式事实保持。 */
final class CustomerDemandFinalSnapshot {
    private CustomerDemandFinalSnapshot(){}
    static ObjectNode merge(ObjectNode baseline,CustomerDemandRuntimeService.ClosureSource source){
        ObjectNode result=baseline.deepCopy();
        var latest=source.criteria();
        for(String field:List.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea")){
            if(source.explicitClears().contains(field)){
                if(latest.has(field))throw conflict();
                if("regionRefs".equals(field))result.putArray(field);else result.putNull(field);
                continue;
            }
            if(!latest.has(field))continue;
            if(("exactLayout".equals(field)||"preferredArea".equals(field))&&!source.resetFields().contains(field)
                    &&result.path(field).isObject()&&latest.path(field).isObject()){
                // 子字段未提及则保留真正正式基线；曾明确全项取消后再添加只取新的确证子项。
                latest.path(field).fields().forEachRemaining(e->((ObjectNode)result.path(field)).set(e.getKey(),e.getValue().deepCopy()));
            }else result.set(field,latest.path(field).deepCopy());
        }
        if(result.path("budgetLowerYuan").isTextual()&&result.path("budgetUpperYuan").isTextual()
                &&new BigDecimal(result.path("budgetLowerYuan").asText()).compareTo(new BigDecimal(result.path("budgetUpperYuan").asText()))>0)
            throw conflict(); // 原下限绝不能因当前更低上限被默默清空/改写。
        var area=result.path("preferredArea");
        if(area.path("minimumSquareMetres").isTextual()&&area.path("maximumSquareMetres").isTextual()
                &&new BigDecimal(area.path("minimumSquareMetres").asText()).compareTo(new BigDecimal(area.path("maximumSquareMetres").asText()))>0)
            throw conflict();
        return result;
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
