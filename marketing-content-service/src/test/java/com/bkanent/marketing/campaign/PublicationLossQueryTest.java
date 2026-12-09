package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzRequestScope;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Operation.PUBLISH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PublicationLossQueryTest {
    @Test
    void listUsesExactBindingAndRejectsBindingChangesBeforeReturningRows() {
        var ledger = mock(PublicationRightsDispositionLedger.class);
        var authority = mock(DepartmentPublicationAuthority.class);
        var beans = new StaticListableBeanFactory();
        var service = new PublicationLossQuery(ledger, authority, beans.getBeanProvider(PublicationLossWorker.ConfirmedFollowUp.class));
        var context = mock(AuthorizationContext.class);
        var verified = mock(VerifiedDomainAuthorization.VerifiedContext.class);
        when(verified.context()).thenReturn(context);
        when(context.actorId()).thenReturn("12");
        when(context.departmentId()).thenReturn(17L);
        var channel = new DepartmentPublicationAuthority.Channel(7, 17, "test", "fixture", 2, true);
        var rebound = new DepartmentPublicationAuthority.Channel(7, 17, "test", "fixture", 3, true);
        var hash = "a".repeat(64);
        var now = Instant.parse("2026-12-04T00:00:00Z");
        var use = new PublicationRightsDispositionLedger.ExactUse("attempt", "receipt", 12, 17, 7, 2,
                "XIAOHONGSHU", "plan", 3, hash, "mwd-draft", 4, hash, "image", 1, hash,
                "SALES_PROMOTION", "original-right", "external-post", now);
        var one = new PublicationRightsDispositionLedger.Loss("00000000-0000-0000-0000-000000000001", use,
                "loss-right", now, now.plusSeconds(259200), PublicationRightsDispositionLedger.Status.MANUAL_REQUIRED, null, null);
        var two = new PublicationRightsDispositionLedger.Loss("00000000-0000-0000-0000-000000000002", use,
                "loss-right", now, now.plusSeconds(259200), PublicationRightsDispositionLedger.Status.MANUAL_REQUIRED, null, null);
        when(ledger.listPublisherHistory(12, 17, 7, 2, "XIAOHONGSHU", "", 2)).thenReturn(java.util.List.of(one, two));
        when(authority.requireLossChannel(7, PUBLISH)).thenReturn(lossChannel(channel));
        try (var proof = mockStatic(VerifiedDomainAuthorization.class); var auth = mockStatic(AuthzRequestScope.class)) {
            proof.when(VerifiedDomainAuthorization::requireVerifiedContext).thenReturn(verified);
            auth.when(() -> AuthzRequestScope.hasOperation(CampaignAuthorizationService.PLAN_CONFIRM)).thenReturn(true);
            var page = service.listMine(7, "", 1);
            assertThat(page.items()).extracting(PublicationLossQuery.Details::lossId).containsExactly(one.lossId());
            assertThat(page.nextAfter()).isEqualTo(one.lossId());
            org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    () -> service.listMine(7, "invalid", 1));
            org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    () -> service.listMine(7, "", 51));
            when(authority.requireLossChannel(7, PUBLISH)).thenReturn(lossChannel(channel), lossChannel(rebound));
            org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    () -> service.listMine(7, "", 1));
            when(context.departmentId()).thenReturn(99L);
            org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    () -> service.listMine(7, "", 1));
            verify(ledger, times(2)).listPublisherHistory(12, 17, 7, 2, "XIAOHONGSHU", "", 2);
            verifyNoMoreInteractions(ledger);
        }
    }

    @Test
    void detailsRequireOriginalPublisherOrConfirmedSuccessorAndSameCurrentAccountBinding() {
        var ledger = mock(PublicationRightsDispositionLedger.class);
        var authority = mock(DepartmentPublicationAuthority.class);
        var handoff = mock(PublicationLossWorker.ConfirmedFollowUp.class);
        var beans = new StaticListableBeanFactory(Map.of("confirmedHandoff", handoff));
        var service = new PublicationLossQuery(ledger, authority, beans.getBeanProvider(PublicationLossWorker.ConfirmedFollowUp.class));
        var lossId = "9a292d2c-46c4-4cab-94c1-146b818f699b";
        var hash = "a".repeat(64);
        var now = Instant.parse("2026-12-04T00:00:00Z");
        var use = new PublicationRightsDispositionLedger.ExactUse("attempt", "receipt", 12, 17, 7, 2,
                "XIAOHONGSHU", "plan", 3, hash, "mwd-draft", 4, hash, "image", 1, hash,
                "SALES_PROMOTION", "original-right", "external-post", now);
        when(ledger.find(lossId)).thenReturn(Optional.of(new PublicationRightsDispositionLedger.Loss(lossId, use,
                "loss-right", now, now.plusSeconds(259200), PublicationRightsDispositionLedger.Status.MANUAL_REQUIRED, null, null)));
        var context = mock(AuthorizationContext.class);
        var verified = mock(VerifiedDomainAuthorization.VerifiedContext.class);
        when(verified.context()).thenReturn(context);
        when(context.actorId()).thenReturn("12");
        when(context.departmentId()).thenReturn(17L);
        when(authority.requireLossChannel(7, PUBLISH)).thenReturn(lossChannel(new DepartmentPublicationAuthority.Channel(7, 17,
                "stable-id", "fixture", 2, true)));
        try (var proof = mockStatic(VerifiedDomainAuthorization.class); var auth = mockStatic(AuthzRequestScope.class)) {
            proof.when(VerifiedDomainAuthorization::requireVerifiedContext).thenReturn(verified);
            auth.when(() -> AuthzRequestScope.hasOperation(CampaignAuthorizationService.PLAN_CONFIRM)).thenReturn(true);
            assertThat(service.find(lossId)).hasValueSatisfying(details -> {
                assertThat(details.rightId()).isEqualTo("loss-right");
                assertThat(details.imageVersion()).isEqualTo(1);
                assertThat(details.targetId()).isEqualTo("external-post");
                assertThat(details.receiptId()).isEqualTo("receipt");
                assertThat(details.deadline()).isEqualTo(now.plusSeconds(259200));
                assertThat(details.status()).isEqualTo("MANUAL_REQUIRED");
            });
            when(context.departmentId()).thenReturn(19L);
            assertThat(service.find(lossId)).isEmpty();
            when(context.departmentId()).thenReturn(17L);
            when(context.actorId()).thenReturn("13");
            when(handoff.currentRecipient(use)).thenReturn(OptionalLong.empty());
            assertThat(service.find(lossId)).isEmpty();
            when(handoff.currentRecipient(use)).thenReturn(OptionalLong.of(13));
            assertThat(service.find(lossId)).isPresent();
            when(authority.requireLossChannel(7, PUBLISH)).thenReturn(lossChannel(new DepartmentPublicationAuthority.Channel(7, 17,
                    "stable-id", "fixture", 3, true)));
            assertThat(service.find(lossId)).isEmpty();
        }
    }
    private static DepartmentPublicationAuthority.LossChannel lossChannel(DepartmentPublicationAuthority.Channel channel) {
        return new DepartmentPublicationAuthority.LossChannel(channel, "XIAOHONGSHU");
    }
}
