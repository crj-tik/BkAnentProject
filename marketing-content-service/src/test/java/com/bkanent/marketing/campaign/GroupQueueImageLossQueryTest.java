package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import static com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Operation.PUBLISH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class GroupQueueImageLossQueryTest {
    private static final String KEY = "00000000-0000-4000-a000-000000000101";
    private static final String GROUP = "a".repeat(64);
    private static final String PREVIEW = "b".repeat(64);
    private static final String IMAGE_HASH = "c".repeat(64);

    @Test
    void reportsEarlierExpiryAndWhereAnExactAlternativeNeedsRecheckWithoutChangingReceipt() {
        var history = mock(PublicationTargetHistory.class);
        var authority = mock(DepartmentPublicationAuthority.class);
        var query = new PublicationVerificationQuery(history, authority);
        var context = mock(AuthorizationContext.class);
        var signed = mock(AuthzResponse.class);
        when(context.actorId()).thenReturn("42");
        when(context.departmentId()).thenReturn(81L);
        when(signed.context()).thenReturn(context);
        var channel = new DepartmentPublicationAuthority.Channel(7, 81, "isolated", "scope", 1, true);
        var rebound = new DepartmentPublicationAuthority.Channel(7, 81, "isolated", "scope", 2, true);
        when(authority.require(7, PUBLISH)).thenReturn(channel);

        long now = Instant.now().getEpochSecond();
        var expired = image(1, now - 120, now - 60L, true);
        var active = image(2, now + 3600, null, false);
        try (var scope = mockStatic(AuthzRequestScope.class)) {
            scope.when(AuthzRequestScope::requireCurrent).thenReturn(signed);
            when(history.groupQueueImageEvidence(eq(42L), eq(81L), eq(7L), eq(1L), eq(KEY), anyLong()))
                    .thenReturn(List.of(expired, active));
            var view = query.groupQueueImageLosses(7, KEY).orElseThrow();
            assertThat(view.queueMessageKey()).isEqualTo(KEY);
            assertThat(view.queueStatus()).isEqualTo("ENQUEUED");
            assertThat(view.externalStatus()).isEqualTo("NOT_VERIFIED");
            assertThat(view.affectedImages()).singleElement().satisfies(item -> {
                assertThat(item.position()).isEqualTo(1);
                assertThat(item.lossReason()).isEqualTo("EXPIRED");
                assertThat(item.originalRightEndedAt()).isEqualTo(Instant.ofEpochSecond(now - 120));
                assertThat(item.coverageStatus()).isEqualTo("ALTERNATE_RIGHT_RECHECK_REQUIRED");
            });
            when(history.groupQueueImageEvidence(eq(42L), eq(81L), eq(7L), eq(1L), eq(KEY), anyLong()))
                    .thenReturn(List.of(expired));
            assertThat(assertThrows(AuthzException.class, () -> query.groupQueueImageLosses(7, KEY)).code())
                    .isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            when(authority.require(7, PUBLISH)).thenReturn(channel, rebound);
            assertThat(assertThrows(AuthzException.class, () -> query.groupQueueImageLosses(7, KEY)).code())
                    .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    private static PublicationTargetHistory.GroupQueueImageEvidence image(int position, long expiry, Long revoked,
                                                                           boolean hasAlternative) {
        String candidate = "candidate-" + position;
        String image = "00000000-0000-4000-a000-00000000000" + position;
        String part = AuthzCanonicalHash.bodyHash(String.join("\n", "trade-case:group-image-right:v1", GROUP,
                Integer.toString(position), candidate, image, "1", IMAGE_HASH, PREVIEW).getBytes(StandardCharsets.UTF_8));
        return new PublicationTargetHistory.GroupQueueImageEvidence(KEY, "receipt", 42, "draft", 1, GROUP,
                "decision", "group", HexFormat.of().parseHex(GROUP), position, image, 1, IMAGE_HASH,
                "right-" + position, part, expiry, revoked, candidate, HexFormat.of().parseHex(PREVIEW), hasAlternative, 7, 1);
    }
}
