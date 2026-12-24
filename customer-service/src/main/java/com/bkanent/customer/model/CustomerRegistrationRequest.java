package com.bkanent.customer.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 统一登记原请求：一种用途、一个模式、一个业务源。 */
public record CustomerRegistrationRequest(String requestId,String roleCode,String mode,
        CustomerUpsertRequest profile,Long sourceProfileId,
        @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) String name,
        @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) String telephone,
        @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) String documentNumber,
        Boolean originalChecked) {
    @Override public String toString(){return "CustomerRegistrationRequest[redacted]";}
}
