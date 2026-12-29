package com.bkanent.interview.service;

/** 仅投递接口，不是身份认证，也不证明短信实际送达。 */
public interface OwnerTradeInvitationDelivery {
    void simulate(String phone, String invitationLink);
}
