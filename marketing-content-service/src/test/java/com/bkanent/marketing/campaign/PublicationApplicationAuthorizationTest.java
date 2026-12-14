package com.bkanent.marketing.campaign;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.bkanent.marketing.campaign.PublicationApplicationAuthorization.*;
import static com.bkanent.marketing.campaign.PublicationWorkGrantLedger.CHANNEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicationApplicationAuthorizationTest {
    private static final Instant AT = Instant.parse("2026-12-14T08:00:00Z");
    private static final Draft DRAFT = new Draft("mwd-1", 7, "a".repeat(64));
    private static final Scope SCOPE = new Scope(31, 12, CHANNEL, "target-2");
    private static final Input INPUT = new Input("request-9", DRAFT, CHANNEL, SCOPE.targetRef());
    private static final UUID BODY = UUID.fromString("f0c2cbf3-27b1-4c86-95e1-f208721ea63b");
    private static final UUID IMAGE = UUID.fromString("6c71196d-c570-4836-a851-85817aa4deff");
    private static final UUID ANOTHER_IMAGE = UUID.fromString("addd11e8-4521-4304-b7db-d95243c50309");
    private static final Origin OWN_CREATION = new Origin(OriginKind.INDEPENDENT_CREATION, null, null);
    private static final Origin EXTRACT = new Origin(OriginKind.BUSINESS_EXTRACT, "listing-1", 44L);

    @Test
    void freezesExactOrderedBodyAndImageEvidenceWithWarningButNoBlock() {
        var items = new ArrayList<>(List.of(body(12), image(IMAGE, 3), image(ANOTHER_IMAGE, 5)));
        var grants = new HashMap<>(Map.of(IMAGE, grant(12, IMAGE, CHANNEL, AT.plusSeconds(72 * 3600)),
                ANOTHER_IMAGE, grant(12, ANOTHER_IMAGE, CHANNEL, AT.plusSeconds(72 * 3600).plusMillis(1))));
        var reviewed = new Reviewed(SCOPE, DRAFT, items);
        var snapshot = new GrantSnapshot(SCOPE, AT, grants);
        var decision = (ReadyForAtomicAcceptance) evaluate(INPUT, reviewed, snapshot);
        items.clear();
        grants.clear();
        assertThat(decision.input()).isEqualTo(INPUT);
        assertThat(decision.checkedAt()).isEqualTo(AT);
        assertThat(decision.authorizations()).extracting(item -> item.material().version()).containsExactly(7L, 3L, 5L);
        assertThat(decision.authorizations()).extracting(item -> item.material().contentHash())
                .containsExactly("a".repeat(64), "b".repeat(64), "b".repeat(64));
        assertThat(decision.authorizations().get(1).material().origin().businessSourceVersion()).isEqualTo(44L);
        assertThat(decision.authorizations().get(0).grant()).isNull();
        assertThat(decision.warnings()).extracting(ExpiryWarning::materialId).containsExactly(IMAGE);
    }

    @Test
    void anyMissingExpiredOrWrongGrantReturnsWholeApplicationWithUnauthorizedItemsOnly() {
        var reviewed = new Reviewed(SCOPE, DRAFT, List.of(body(12), image(IMAGE, 3), image(ANOTHER_IMAGE, 5)));
        for (var bad : List.of(grant(13, IMAGE, CHANNEL, null), grant(12, BODY, CHANNEL, null),
                grant(12, IMAGE, "ON_SITE", null), grant(12, IMAGE, CHANNEL, AT))) {
            var result = evaluate(INPUT, reviewed, new GrantSnapshot(SCOPE, AT, Map.of(IMAGE, bad,
                    ANOTHER_IMAGE, grant(12, ANOTHER_IMAGE, CHANNEL, null))));
            assertThat(result).isEqualTo(new ReturnedToDraft(List.of(IMAGE)));
        }
        assertThat(evaluate(INPUT, reviewed, new GrantSnapshot(SCOPE, AT, Map.of())))
                .isEqualTo(new ReturnedToDraft(List.of(IMAGE, ANOTHER_IMAGE)));
        assertThat(evaluate(INPUT, new Reviewed(SCOPE, DRAFT, List.of(body(13))),
                new GrantSnapshot(SCOPE, AT, Map.of()))).isEqualTo(new ReturnedToDraft(List.of(BODY)));
    }

    @Test
    void refusesChangedDraftTargetChannelOrForeignScopeAndRequiresBody() {
        var reviewed = new Reviewed(SCOPE, DRAFT, List.of(body(12)));
        var snapshot = new GrantSnapshot(SCOPE, AT, Map.of());
        assertThatThrownBy(() -> evaluate(new Input("new", new Draft("mwd-1", 8, "a".repeat(64)),
                CHANNEL, "target-2"), reviewed, snapshot)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> evaluate(new Input("new", DRAFT, CHANNEL, "different"), reviewed, snapshot))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> evaluate(new Input("new", DRAFT, "ON_SITE", "target-2"), reviewed, snapshot))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> evaluate(INPUT, reviewed,
                new GrantSnapshot(new Scope(32, 12, CHANNEL, "target-2"), AT, Map.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Reviewed(SCOPE, DRAFT, List.of(image(IMAGE, 3))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Origin(OriginKind.BUSINESS_EXTRACT, "listing-1", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Material body(long creator) {
        return new Material(Slot.BODY, BODY, 7, "a".repeat(64), creator, OWN_CREATION);
    }

    private static Material image(UUID uuid, long version) {
        return new Material(Slot.IMAGE, uuid, version, "b".repeat(64), 19, EXTRACT);
    }

    private static PublicationWorkGrantLedger.GrantEvidence grant(long user, UUID uuid, String channel, Instant expires) {
        return new PublicationWorkGrantLedger.GrantEvidence(UUID.randomUUID(), 1, user, uuid, channel,
                AT.minusSeconds(1), AT.minusSeconds(1), expires);
    }
}
