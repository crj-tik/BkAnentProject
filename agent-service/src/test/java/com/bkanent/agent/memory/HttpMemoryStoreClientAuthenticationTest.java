package com.bkanent.agent.memory;

import com.bkanent.agent.config.MemoryServiceProperties;
import com.bkanent.agent.security.AgentPrincipalException;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.common.rag.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class HttpMemoryStoreClientAuthenticationTest {
    @Test void realUserBearerAndOwnerAreSentAndAuthorityRecheckedWithoutServiceFallback() {
        var credentials = mock(AgentRagCredentialLeaseStore.class);
        when(credentials.currentUserId()).thenReturn("7");
        when(credentials.credentials("7")).thenReturn(new RagCredentialContext("user-token"));
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var properties = new MemoryServiceProperties(); properties.setBaseUrl("http://memory.test");
        var client = new HttpMemoryStoreClient(builder, properties, credentials);
        server.expect(requestTo(org.hamcrest.Matchers.containsString("sessionId=session")))
                .andExpect(header("Authorization", "Bearer user-token"))
                .andExpect(header("X-Memory-Owner", "7"))
                .andRespond(withSuccess("{\"code\":\"0\",\"data\":null}", MediaType.APPLICATION_JSON));
        assertThat(client.getSessionMemory("session")).isEmpty();
        verify(credentials, times(2)).credentials("7"); server.verify();
    }
    @Test void refusedSessionIsNotTreatedAsMissingDataOrAnUpstreamCrash() {
        var credentials = mock(AgentRagCredentialLeaseStore.class);
        when(credentials.currentUserId()).thenReturn("7");
        when(credentials.credentials("7")).thenReturn(new RagCredentialContext("user-token"));
        var builder = RestClient.builder().defaultStatusHandler(status -> status.isError(), (request, response) -> {
            throw new IllegalStateException("upstream error");
        });
        var server = MockRestServiceServer.bindTo(builder).build();
        var properties = new MemoryServiceProperties();
        properties.setBaseUrl("http://memory.test");
        var client = new HttpMemoryStoreClient(builder, properties, credentials);
        server.expect(requestTo(org.hamcrest.Matchers.containsString("sessionId=not-mine")))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));
        server.expect(requestTo(org.hamcrest.Matchers.containsString("sessionId=unavailable")))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(() -> client.getSessionMemory("not-mine")).isInstanceOf(AgentPrincipalException.class);
        assertThatThrownBy(() -> client.getSessionMemory("unavailable")).isInstanceOf(IllegalStateException.class);
        server.verify();
    }

    @Test void exactArtifactLookupSendsAllThreeReferencesWithOwnerAndDistinguishesMissing() {
        var credentials = mock(AgentRagCredentialLeaseStore.class);
        when(credentials.currentUserId()).thenReturn("7");
        when(credentials.credentials("7")).thenReturn(new RagCredentialContext("user-token"));
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var properties = new MemoryServiceProperties();
        properties.setBaseUrl("http://memory.test");
        var client = new HttpMemoryStoreClient(builder, properties, credentials);
        server.expect(requestTo(org.hamcrest.Matchers.endsWith("?artifactId=a&taskId=t&sessionId=s")))
                .andExpect(header("Authorization", "Bearer user-token"))
                .andExpect(header("X-Memory-Owner", "7"))
                .andRespond(withSuccess("{\"success\":true,\"code\":\"0\",\"data\":null}", MediaType.APPLICATION_JSON));
        assertThat(client.findTaskArtifact("t", "s", "a")).isEmpty();
        verify(credentials, times(2)).credentials("7");
        server.verify();
    }
    @Test void missingOrRevokedUserStopsBeforeMemoryNetworkRequest() {
        var credentials = mock(AgentRagCredentialLeaseStore.class);
        when(credentials.currentUserId()).thenThrow(new RagException(RagErrorCode.AUTHENTICATION_FAILED));
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var properties = new MemoryServiceProperties(); properties.setBaseUrl("http://memory.test");
        var client = new HttpMemoryStoreClient(builder, properties, credentials);
        assertThatThrownBy(() -> client.getSessionMemory("session")).isInstanceOf(RagException.class);
        server.verify();
    }
}
