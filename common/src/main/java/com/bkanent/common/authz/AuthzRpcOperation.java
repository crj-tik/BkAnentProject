package com.bkanent.common.authz;

/** Service-operation ACL entries, separate from users' business permissions. */
public enum AuthzRpcOperation {
    RESOLVE_REQUEST_AUTHORIZATION, VALIDATE_DELEGATION, REFRESH_AUTHORIZATION, BIND_EXECUTION, CHECK_SIGNING_BROKER_PAIR, CHECK_SIGNING_REGISTRATION_PAIR, CHECK_SIGNING_CORRECTION_PAIR
}
