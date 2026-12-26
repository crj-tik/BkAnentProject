package com.bkanent.customer.service;

import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import java.util.List;
import java.util.UUID;

/** 原始责任与依原案实际完成而取得的责任分别取证，不改旧案和原始创建记录。 */
final class CustomerHrCompletedLineage {
    record Party(long user,long broker) {
        boolean valid() { return user>0 && broker>0; }
    }
    record Hop(UUID ref,long version,String target,String receipt,Party before,Party after) {
        String digest() {
            return HrHandoffCompletionEvidence.digest("customer:hr-completed-responsibility:v1\n"+ref+"\n"+version
                    +"\n"+target+"\n"+receipt+"\n"+before.user()+"\n"+before.broker()+"\n"+after.user()+"\n"+after.broker());
        }
    }
    @FunctionalInterface
    interface Reader {
        List<Hop> completed(String kind,long id);
        default java.util.Map<Long,List<Hop>> completedBatch(String kind,List<Long> ids){
            var result=new java.util.LinkedHashMap<Long,List<Hop>>();
            for(long id:ids)result.put(id,completed(kind,id));
            return result;
        }
    }
    static boolean matches(List<Hop> hops,Party origin,Party current){
        if(hops==null||!origin.valid()||!current.valid())return false;
        var cases=new java.util.HashSet<UUID>();var expected=origin;
        for(var hop:hops){
            if(!hop.before().equals(expected)||!hop.after().valid()||hop.before().user()==hop.after().user()
                    ||!cases.add(hop.ref()))return false;
            expected=hop.after();
        }
        return expected.equals(current);
    }
    static final Reader PRISTINE=(kind,id)->List.of();
    private CustomerHrCompletedLineage() { }
}
