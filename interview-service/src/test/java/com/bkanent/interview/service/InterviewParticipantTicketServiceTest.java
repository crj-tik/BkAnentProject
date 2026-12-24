package com.bkanent.interview.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import com.bkanent.interview.entity.InterviewParticipantTicketEntity;
import com.bkanent.interview.entity.InterviewSessionEntity;
import com.bkanent.interview.mapper.InterviewParticipantTicketMapper;
import com.bkanent.interview.mapper.InterviewSessionMapper;
import com.bkanent.interview.security.InterviewAuthorizationScope;
import com.bkanent.interview.security.InterviewAuthzFixture;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InterviewParticipantTicketServiceTest {
    private InterviewParticipantTicketMapper mapper;
    private InterviewAuthorizationService authorization;
    private InterviewParticipantTicketService service;
    private InterviewAuthorizationScope.Scope scope;

    @BeforeAll
    static void initializeLambdaMetadata() {
        // 与服务实际MyBatisPlus列映射一致；原测试Configuration默认不转下划线。
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "ticket-test"),
                InterviewParticipantTicketEntity.class);
    }

    @BeforeEach
    void setUp() {
        mapper = mock(InterviewParticipantTicketMapper.class);
        authorization = mock(InterviewAuthorizationService.class);
        InterviewAuthorizationProperties properties = new InterviewAuthorizationProperties();
        properties.setEnabled(true);
        service = new InterviewParticipantTicketService(mapper, properties, authorization);
        when(authorization.requireTicketRevocation(12L)).thenReturn(InterviewAuthorizationService.INITIATE);
        scope = InterviewAuthorizationScope.open(InterviewAuthzFixture.response("202",
                List.of(InterviewAuthorizationService.READ, InterviewAuthorizationService.RESPOND,
                        InterviewAuthorizationService.INITIATE)));
    }

    @AfterEach
    void clearScope() { scope.close(); }

    @Test
    void issueStoresOnlyHashedValueAndBindsTheAuthenticatedActorAndPurpose() {
        when(mapper.insert(any(InterviewParticipantTicketEntity.class))).thenAnswer(call -> {
            ((InterviewParticipantTicketEntity) call.getArgument(0)).setId(44L);
            return 1;
        });
        LocalDateTime before = LocalDateTime.now().plusMinutes(14);

        InterviewParticipantTicketService.IssuedCredential issued = service.issue(12L,
                InterviewParticipantTicketService.RESPOND);

        ArgumentCaptor<InterviewParticipantTicketEntity> inserted =
                ArgumentCaptor.forClass(InterviewParticipantTicketEntity.class);
        verify(mapper).insert(inserted.capture());
        InterviewParticipantTicketEntity row = inserted.getValue();
        assertEquals(12L, row.getSessionId());
        assertEquals(202L, row.getUserId());
        assertEquals(InterviewParticipantTicketService.RESPOND, row.getPurpose());
        assertEquals(1, row.getRevision());
        assertEquals(43, issued.credential().length());
        assertNotEquals(issued.credential(), row.getTicketHash());
        assertEquals(64, row.getTicketHash().length());
        assertTrue(issued.expiresAt().isAfter(before));
        assertEquals(issued.credentialId(), row.getId());
        verify(authorization).requireRespondent(12L);
    }

    @Test
    void validationScopesTheLookupToSessionActorPurposeAndExpiry() {
        InterviewParticipantTicketEntity row = new InterviewParticipantTicketEntity();
        row.setId(44L);
        row.setSessionId(12L);
        row.setUserId(202L);
        row.setPurpose(InterviewParticipantTicketService.READ);
        row.setTicketHash("a".repeat(64));
        row.setRevision(1);
        row.setExpiresAt(LocalDateTime.now().plusMinutes(5));
        when(mapper.selectOne(any())).thenReturn(row);

        var lease = service.validate(12L, "A".repeat(43), InterviewParticipantTicketService.READ);

        assertNotNull(lease);
        assertEquals(202L, lease.userId());
        assertEquals(12L, lease.sessionId());
        assertEquals(InterviewParticipantTicketService.READ, lease.purpose());
        ArgumentCaptor<LambdaQueryWrapper<InterviewParticipantTicketEntity>> query =
                ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(mapper).selectOne(query.capture());
        query.getValue().getSqlSegment();
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(12L));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(202L));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(InterviewParticipantTicketService.READ));
    }

    @Test
    void longLivedStreamLeaseRecheckBindsTheFullCredentialTupleAndRejectsMissingCurrentRow() {
        var lease = new InterviewParticipantTicketService.CredentialLease(44L, 12L, 202L,
                InterviewParticipantTicketService.READ, "b".repeat(64), 3,
                LocalDateTime.now().plusMinutes(5));
        when(mapper.selectCount(any())).thenReturn(0L);

        assertFalse(service.isCurrent(lease));

        ArgumentCaptor<LambdaQueryWrapper<InterviewParticipantTicketEntity>> query =
                ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(mapper).selectCount(query.capture());
        query.getValue().getSqlSegment();
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(44L));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(12L));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(202L));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(InterviewParticipantTicketService.READ));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue("b".repeat(64)));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(3));
    }

    @Test
    void creatorRevokesEvenOwnCredentialOnlyAfterRealInitiatorGateAndExactRevision() {
        InterviewParticipantTicketEntity row = new InterviewParticipantTicketEntity();
        row.setId(44L);
        row.setSessionId(12L);
        row.setUserId(202L);
        row.setRevision(3);
        when(mapper.selectOne(any())).thenReturn(row);
        when(mapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenReturn(1);

        assertTrue(service.revoke(12L, 44L));

        ArgumentCaptor<LambdaUpdateWrapper<InterviewParticipantTicketEntity>> update =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(mapper).update(isNull(), update.capture());
        update.getValue().getSqlSegment();
        assertTrue(update.getValue().getParamNameValuePairs().containsValue(44L));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue(12L));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue(3));
        String writes = update.getValue().getSqlSet();
        assertTrue(writes.contains("revoked_by_user_id") && writes.contains("revoked_by_permission_revision")
                && writes.contains("revoked_operation"));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue(202L));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue(InterviewAuthorizationService.INITIATE));
        verify(authorization).requireTicketRevocation(12L);
    }

    @Test
    void respondentCannotManageEvenOwnCredentialBeforeAnyTicketLookup() {
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(authorization)
                .requireTicketRevocation(12L);
        AuthzException denied = assertThrows(AuthzException.class, () -> service.revoke(12L, 44L));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, denied.code());
        verify(authorization).requireTicketRevocation(12L);
        verifyNoInteractions(mapper);
    }

    @Test
    void explicitBusinessWideReadDoesNotGrantCredentialManagementWithoutCreatorRelation() {
        scope.close();
        scope = InterviewAuthorizationScope.open(InterviewAuthzFixture.response("202",
                List.of(InterviewAuthorizationService.READ_ALL, InterviewAuthorizationService.INITIATE)));
        InterviewAuthorizationProperties properties = new InterviewAuthorizationProperties();
        properties.setEnabled(true);
        InterviewParticipantService participants = mock(InterviewParticipantService.class);
        var current = new InterviewAuthorizationService(properties, mock(InterviewSessionMapper.class), participants);
        assertTrue(current.isBusinessWideReader());
        var tickets = new InterviewParticipantTicketService(mapper, properties, current);
        AuthzException denied = assertThrows(AuthzException.class, () -> tickets.revoke(12L, 44L));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, denied.code());
        verify(participants).hasConfirmedRelation(12L, 202L, InterviewParticipantService.CREATE);
        verifyNoInteractions(mapper);
    }

    @Test
    void onlyExactRolePermissionMayRevokeAnExistingOtherSceneTicket() {
        InterviewAuthorizationProperties properties = new InterviewAuthorizationProperties();
        properties.setEnabled(true);
        InterviewParticipantService participants = mock(InterviewParticipantService.class);
        InterviewSessionMapper sessions = mock(InterviewSessionMapper.class);
        var current = new InterviewAuthorizationService(properties, sessions, participants);
        var tickets = new InterviewParticipantTicketService(mapper, properties, current);
        var ops = List.of(InterviewAuthorizationService.INITIATE, InterviewAuthorizationService.CREDENTIAL_REVOKE_ALL);

        scope.close();
        scope = InterviewAuthorizationScope.open(InterviewAuthzFixture.response("202",
                List.of(InterviewAuthorizationService.INITIATE, InterviewAuthorizationService.READ_ALL), false));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, assertThrows(AuthzException.class,
                () -> tickets.revoke(12L, 44L)).code());
        verifyNoInteractions(mapper);
        scope.close();
        scope = InterviewAuthorizationScope.open(InterviewAuthzFixture.response("202",
                List.of(InterviewAuthorizationService.INITIATE, InterviewAuthorizationService.READ_ALL), true));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED, assertThrows(AuthzException.class,
                () -> tickets.revoke(12L, 44L)).code());
        verifyNoInteractions(mapper);

        scope.close();
        scope = InterviewAuthorizationScope.open(InterviewAuthzFixture.response("202", ops, false));
        assertThrows(AuthzException.class, () -> tickets.revoke(12L, 44L));
        verifyNoInteractions(mapper);
        when(sessions.selectById(12L)).thenReturn(new InterviewSessionEntity());
        InterviewParticipantTicketEntity row = new InterviewParticipantTicketEntity();
        row.setId(44L); row.setSessionId(12L); row.setUserId(303L); row.setRevision(1);
        when(mapper.selectOne(any())).thenReturn(row);
        when(mapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenReturn(1, 0);
        assertTrue(tickets.revoke(12L, 44L));
        assertFalse(tickets.revoke(12L, 44L)); // 同一已撤票不可再次更新
        ArgumentCaptor<LambdaUpdateWrapper<InterviewParticipantTicketEntity>> update =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(mapper, times(2)).update(isNull(), update.capture());
        var actual = update.getAllValues().get(0);
        assertTrue(actual.getSqlSegment().contains("expires_at"));
        assertTrue(actual.getSqlSet().contains("revoked_by_user_id"));
        assertTrue(actual.getParamNameValuePairs().containsValue(202L));
        assertTrue(actual.getParamNameValuePairs().containsValue(InterviewAuthorizationService.CREDENTIAL_REVOKE_ALL));
    }

    @Test
    void revokingAnotherUsersCredentialRequiresInitiatorAuthorization() {
        InterviewParticipantTicketEntity row = new InterviewParticipantTicketEntity();
        row.setId(44L);
        row.setSessionId(12L);
        row.setUserId(303L);
        row.setRevision(1);
        when(mapper.selectOne(any())).thenReturn(row);
        when(mapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenReturn(1);

        assertTrue(service.revoke(12L, 44L));

        var order = inOrder(authorization, mapper);
        order.verify(authorization).requireTicketRevocation(12L);
        order.verify(mapper).selectOne(any());
        order.verify(mapper).update(isNull(), any(LambdaUpdateWrapper.class));
    }
}
