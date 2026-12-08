package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class PublicationLoginQrStoreTest {
    @Test
    void qrRequiresOriginalActorExactAccountAndActiveLoginWait() {
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:campaign/publication-workflow-fixture.sql").build();
        try (var subjects = mockStatic(VerifiedDomainAuthorization.class)) {
            subjects.when(VerifiedDomainAuthorization::requireActorId).thenReturn(42L);
            var authority = mock(DepartmentPublicationAuthority.class);
            var channel = new DepartmentPublicationAuthority.Channel(7, 8, "account", "endpoint", 1, true);
            var unrelated = new DepartmentPublicationAuthority.Channel(9, 8, "another", "other-endpoint", 1, true);
            when(authority.require(7, DepartmentPublicationAuthority.Operation.PUBLISH)).thenReturn(channel);
            when(authority.require(9, DepartmentPublicationAuthority.Operation.PUBLISH)).thenReturn(unrelated);
            var jdbc = new JdbcTemplate(database);
            var json = new ObjectMapper();
            var store = new PublicationLoginQrStore(authority, jdbc, json);
            var expires = Instant.now().plusSeconds(90);
            var qr = store.register(channel, 42, expires, expires.toEpochMilli(), new byte[]{1, 2});
            assertThat(store.read(7, qr.reference())).isNull();

            var wait = json.createObjectNode();
            var view = wait.putObject("payload").putObject("view").put("qrRef", qr.reference());
            view.putObject("target").put("accountId", "7");
            jdbc.update("""
                    INSERT INTO marketing_publication_workflow(task_id,actor_user_id,department_id,run_id,session_id,stage,wait_json,expires_ms)
                    VALUES(?,?,?,?,?,'WAITING_LOGIN',?,?)
                    """, "task", 42, 8, "run", "session", wait.toString(), expires.toEpochMilli());
            assertThat(store.read(7, qr.reference())).containsExactly(1, 2);
            assertThat(store.read(9, qr.reference())).isNull();
            subjects.when(VerifiedDomainAuthorization::requireActorId).thenReturn(43L);
            assertThat(store.read(7, qr.reference())).isNull();
            subjects.when(VerifiedDomainAuthorization::requireActorId).thenReturn(42L);
            jdbc.update("UPDATE marketing_publication_workflow SET stage='WAITING_CONFIRM' WHERE task_id=?", "task");
            assertThat(store.read(7, qr.reference())).isNull();
        } finally {
            database.shutdown();
        }
    }
}
