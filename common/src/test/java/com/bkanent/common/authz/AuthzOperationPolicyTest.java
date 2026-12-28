package com.bkanent.common.authz;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AuthzOperationPolicyTest {
    @Test
    void onlySignedExplicitlyGrantedBusinessOperationsAreAllowed() {
        assertThat(AuthzOperationPolicy.formerBaselineOperations()).hasSize(26);
        assertThat(AuthzOperationPolicy.contextOperations(List.of())).isEmpty();
        for (String code : AuthzOperationPolicy.formerBaselineOperations()) {
            assertThat(AuthzOperationPolicy.requiredPermissions(Set.of(code))).containsExactly(code);
            assertThat(AuthzOperationPolicy.allows(code, List.of(code), List.of())).isFalse();
            assertThat(AuthzOperationPolicy.allows(code, List.of(), List.of(code))).isFalse();
            assertThat(AuthzOperationPolicy.allows(code, List.of(code), List.of(code))).isTrue();
        }
    }
}
