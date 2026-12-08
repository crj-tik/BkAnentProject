package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.bkanent.marketing.draft.DraftImageCandidateLedger.DraftRef;
import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

class DraftImageSelectionServiceTest {
    @Test
    void independentImageRequiresPrivatePublicationAndExplicitSelectionIntoOnlyOneCurrentDraft() {
        var source = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:draft/image-selection-fixture.sql").build();
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("SET MODE MySQL");
        var json = new ObjectMapper();
        var drafts = new MarketingDraftJdbcStore(jdbc, json);
        var service = new DraftImageSelectionService(jdbc, drafts);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        String contentHash = "a".repeat(64);
        var a = new DraftRef("mwd-" + UUID.randomUUID(), 1, contentHash);
        var b = new DraftRef("mwd-" + UUID.randomUUID(), 1, contentHash);
        var other = new DraftRef("mwd-" + UUID.randomUUID(), 1, contentHash);
        var image = new ImageRef(UUID.randomUUID(), 1, "b".repeat(64));
        String batch = UUID.randomUUID().toString();
        var draftBody = json.createObjectNode().put("body", "history must remain unchanged");
        draftBody.putArray("assetRefs");
        try (var permission = mockStatic(AuthzRequestScope.class); var owner = mockStatic(VerifiedDomainAuthorization.class)) {
            tx.executeWithoutResult(status -> {
                for (var draft : List.of(a, b, other)) {
                    drafts.newDraft(draft.contentId(), draft.equals(other) ? 8 : 7);
                    drafts.revision(draft.contentId(), 1, contentHash, draftBody, json.createObjectNode(), Instant.now());
                }
                jdbc.update("INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES (?,?,?)", batch, 7, 21);
                jdbc.update("""
                        INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES (?,?,?,?,?)
                        """, batch, UUID.randomUUID().toString(), image.imageUuid().toString(), image.version(), image.contentHash());
            });
            owner.when(VerifiedDomainAuthorization::requireActorId).thenReturn(7L);
            assertThatThrownBy(() -> tx.execute(status -> service.select(b, image)))
                    .isInstanceOfSatisfying(AuthzException.class, error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
            ImageRef published = tx.execute(status -> service.publishPrivate(image));
            List<ImageRef> before = tx.execute(status -> service.selected(b));
            List<ImageRef> independent = tx.execute(status -> service.independentPublications());
            assertThat(published).isEqualTo(image);
            assertThat(independent).containsExactly(image);
            assertThat(before).isEmpty();
            assertThatThrownBy(() -> tx.execute(status -> service.select(other, image))).isInstanceOf(AuthzException.class);
            ImageRef selected = tx.execute(status -> service.select(b, image));
            ImageRef repeated = tx.execute(status -> service.select(b, image));
            List<ImageRef> forB = tx.execute(status -> service.selected(b));
            List<ImageRef> forA = tx.execute(status -> service.selected(a));
            assertThat(selected).isEqualTo(image);
            assertThat(repeated).isEqualTo(image);
            assertThat(forB).containsExactly(image);
            assertThat(forA).isEmpty();
            owner.when(VerifiedDomainAuthorization::requireActorId).thenReturn(8L);
            List<ImageRef> privateToAnotherActor = tx.execute(status -> service.independentPublications());
            assertThat(privateToAnotherActor).isEmpty();
            assertThatThrownBy(() -> tx.execute(status -> service.select(other, image))).isInstanceOf(AuthzException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_draft_image_batch WHERE draft_content_id IS NULL", Integer.class)).isOne();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_draft_image_selection", Integer.class)).isOne();
            assertThat(jdbc.queryForList("SELECT draft_json FROM marketing_workflow_draft_revision", String.class))
                    .containsOnly(draftBody.toString());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_approval", Integer.class)).isZero();
        } finally {
            source.shutdown();
        }
    }
}
