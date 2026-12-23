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
    interface Reader { List<Hop> completed(String kind,long id); }
    static final Reader PRISTINE=(kind,id)->List.of();
    private CustomerHrCompletedLineage() { }
}
