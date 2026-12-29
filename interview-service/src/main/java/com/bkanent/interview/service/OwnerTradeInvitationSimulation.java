package com.bkanent.interview.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 仅显式隔离演练：不发送短信、不访问网络、不保存手机号或链接。 */
@Component
@Profile("owner-invitation-rehearsal")
@ConditionalOnProperty(name="interview.owner-trade.invitation-simulation-enabled",havingValue="true")
public final class OwnerTradeInvitationSimulation implements OwnerTradeInvitationDelivery {
    @Override public void simulate(String phone,String invitationLink) {
        if(phone==null||!phone.matches("\\+?[0-9]{7,15}")||invitationLink==null
                ||!invitationLink.matches("/interviews/external/respond#sessionId=[1-9][0-9]*&exchangeRef=oi1_[A-Za-z0-9_-]{43}"))
            throw new IllegalArgumentException("invalid isolated invitation");
    }
}
