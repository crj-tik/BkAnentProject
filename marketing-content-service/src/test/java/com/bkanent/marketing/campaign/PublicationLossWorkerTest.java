package com.bkanent.marketing.campaign;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static com.bkanent.marketing.campaign.PublicationLossScanStore.Position;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PublicationLossWorkerTest {
    private static final Instant TIME = Instant.parse("2026-12-04T01:00:00Z");
    private static final String HASH = "a".repeat(64);
    private static final Position START = new Position(0, null, "", "", "");
    private static final ExactUse USE = new ExactUse("attempt", "receipt", 21, 42, 7, 2, "XIAOHONGSHU",
            "plan", 1, HASH, "draft", 3, HASH, "image", 2, HASH, "SALES_PROMOTION", "original-right", "post", TIME);
    private static final Loss ITEM = new Loss("loss", USE, "lost-right", TIME.plusSeconds(2), TIME.plusSeconds(259202),
            Status.MANUAL_REQUIRED, null, null);

    private final PublicationLossScanStore positions = mock(PublicationLossScanStore.class);
    private final PublicationRightsReviewLedger rights = mock(PublicationRightsReviewLedger.class);
    private final PublicationRightsDispositionLedger ledger = mock(PublicationRightsDispositionLedger.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PublicationLossNoticeSender sender = mock(PublicationLossNoticeSender.class);
    private final OnSiteDisplay display = mock(OnSiteDisplay.class);
    private final PublicationLossWorker.ConfirmedFollowUp nextOwner = mock(PublicationLossWorker.ConfirmedFollowUp.class);
    private final PublicationLossWorker worker = new PublicationLossWorker(positions, rights, ledger,
            provider(sender), provider(display), provider(nextOwner), jdbc);

    @Test
    void cursorDoesNotMistakeIndependentCoverageHintForCurrentEvidence() {
        var cursor = new Position(7, TIME, "lost-right", "", "");
        when(positions.get("rights")).thenReturn(cursor);
        when(rights.findPublishedUses("lost-right", "", 40)).thenReturn(List.of(new PublicationRightsReviewLedger.PublishedUse(
                USE.attemptId(), "lost-right", 21, 42, 7, 2, USE.platform(), "plan", 1, "draft", 3,
                USE.imageUuid(), 2, USE.purpose(), TIME, "original-right", true)));
        worker.scanRights(TIME.plusSeconds(20));
        var ordered = inOrder(ledger, positions);
        ordered.verify(ledger).trackFromHistory(USE.attemptId(), USE.imageUuid(), TIME.plusSeconds(20));
        ordered.verify(positions).advance("rights", cursor, cursor.afterAttempt(USE.attemptId()));
    }

    @Test
    void sendsOnlyToEligiblePublisherAndConfirmedSuccessorAfterRevalidation() {
        noticesPage();
        scope(21);
        scope(22);
        when(sender.eligible(21, 42, CampaignAuthorizationService.PLAN_CONFIRM)).thenReturn(false);
        when(sender.eligible(22, 42, CampaignAuthorizationService.PLAN_CONFIRM)).thenReturn(true);
        when(nextOwner.currentRecipient(USE)).thenReturn(OptionalLong.of(22));
        when(ledger.revalidateActive(eq("loss"), any())).thenReturn(Optional.of(ITEM));
        worker.scanNotices();
        verify(sender, never()).send(eq(ITEM), eq(21L), any());
        verify(sender).send(eq(ITEM), eq(22L), any());
        verify(positions).acknowledge("loss", 22);
        when(positions.acknowledged("loss", 22)).thenReturn(true);
        worker.scanNotices();
        verify(sender, times(1)).send(eq(ITEM), eq(22L), any());
    }

    @Test
    void uncertainNoticeAcknowledgmentIsRetriedWithoutMarkingSentAndRestoredCoverageSendsNothing() {
        noticesPage();
        scope(21);
        when(sender.eligible(21, 42, CampaignAuthorizationService.PLAN_CONFIRM)).thenReturn(true);
        when(nextOwner.currentRecipient(USE)).thenReturn(OptionalLong.empty());
        when(ledger.revalidateActive(eq("loss"), any())).thenReturn(Optional.of(ITEM), Optional.of(ITEM), Optional.empty());
        doThrow(new IllegalStateException("lost result")).when(sender).send(eq(ITEM), eq(21L), any());
        worker.scanNotices();
        worker.scanNotices();
        verify(sender, times(1)).send(eq(ITEM), eq(21L), any());
        verify(positions, never()).acknowledge(anyString(), anyLong());
    }

    @Test
    void workerDoesNotSendAnExternalCandidateToTheDisplayAdapter() {
        when(positions.get("display")).thenReturn(START);
        var due = TIME.plusSeconds(259210);
        when(ledger.listDueAfter("", 20, due)).thenReturn(List.of(ITEM));
        worker.scanDue(due);
        verify(ledger, never()).disposeDue(anyString(), any(), any());
        verifyNoInteractions(display);
    }

    private void noticesPage() {
        when(positions.get("notices")).thenReturn(START);
        when(ledger.listActiveAfter("", 20)).thenReturn(List.of(ITEM));
    }

    private void scope(long actor) {
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(), eq(actor), eq(7L), eq(42L),
                eq(2L), eq("XIAOHONGSHU"))).thenReturn(List.of("PUBLISH"));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> result = mock(ObjectProvider.class);
        when(result.getIfUnique()).thenReturn(value);
        return result;
    }
}
