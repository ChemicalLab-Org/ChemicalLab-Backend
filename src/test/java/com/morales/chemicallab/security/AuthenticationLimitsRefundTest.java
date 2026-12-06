package com.morales.chemicallab.security;

import com.morales.chemicallab.dto.LoginRequest;
import com.morales.chemicallab.exception.*;
import com.morales.chemicallab.repository.*;
import com.morales.chemicallab.security.audit.AuditUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static com.morales.chemicallab.security.AuthenticationLimitStore.Bucket;

/** An infrastructure failure must not consume the attempt budget; a validated outcome must. */
class AuthenticationLimitsRefundTest {
    final AuthenticationLimitStore store = mock(AuthenticationLimitStore.class);
    final ClientOriginResolver origins = mock(ClientOriginResolver.class);
    final UserAccountRepository users = mock(UserAccountRepository.class);
    final AuthenticationLimits limits = new AuthenticationLimits(store, origins, users, mock(StudentProfileRepository.class));

    @AfterEach void clear() { RequestContextHolder.resetRequestAttributes(); }

    void request() { RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest())); }

    LoginRequest login() { return new LoginRequest("alumno", "clave-ficticia"); }

    @SuppressWarnings("unchecked")
    List<Bucket> refunded() {
        ArgumentCaptor<Collection<Bucket>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(store).refund(captor.capture());
        return new ArrayList<>(captor.getValue());
    }

    @Test void auditFailureAfterLoginBudgetReturnsEveryBucketThisRequestConsumed() {
        request();
        when(origins.resolve(any())).thenReturn("203.0.113.9");
        when(users.findByUsername("alumno")).thenReturn(Optional.empty());
        when(store.allowLogin(any())).thenReturn(true);
        limits.request(new MockHttpServletRequest());
        limits.login(login());
        limits.refundInfrastructureFailure(new AuditUnavailableException());
        var buckets = refunded();
        // global:second, global:minute, origin, identifier and the concealed login budget
        assertThat(buckets).hasSize(5);
        assertThat(buckets).extracting(Bucket::key).anyMatch(k -> k.startsWith("identifier:")).anyMatch(k -> k.startsWith("login-missing:"));
    }

    @Test void passwordChangeBudgetIsReturnedOnDatabaseAndTimeoutFailures() {
        for (RuntimeException failure : List.of(new TransactionTimedOutException("3s"), new CannotAcquireLockException("lock"),
                new jakarta.persistence.PessimisticLockException(), new AuthenticationLimitException(503, 30))) {
            reset(store);
            request();
            var principal = new SessionPrincipal(7L, "alumno", UUID.randomUUID(), 1L, com.morales.chemicallab.entity.Role.ESTUDIANTE, true);
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(principal, null));
            try {
                limits.change();
                limits.refundInfrastructureFailure(failure);
                assertThat(refunded()).extracting(Bucket::key).singleElement().satisfies(k -> assertThat(k).startsWith("change-account:"));
            } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }
        }
    }

    @Test void validatedOutcomesKeepTheAttemptCounted() {
        for (Throwable outcome : List.of(new LoginRejectedException("PASSWORD_MISMATCH"), new CurrentPasswordInvalidException(),
                new IllegalArgumentException("distinta"), new AuthenticationLimitException(429, 5),
                new org.springframework.security.authentication.BadCredentialsException("x"),
                new jakarta.persistence.EntityNotFoundException("x"), new IllegalStateException("bug de aplicación"))) {
            reset(store);
            request();
            limits.resetUser(9L);
            limits.refundInfrastructureFailure(outcome);
            verify(store, never()).refund(any());
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test void aWrappedInfrastructureCauseIsRecognisedButAWrappedValidationIsNot() {
        request();
        limits.resetUser(9L);
        limits.refundInfrastructureFailure(new RuntimeException("envoltorio", new java.sql.SQLException("la base cerró la conexión", "08006")));
        verify(store).refund(any());
        reset(store);
        request();
        limits.resetUser(9L);
        limits.refundInfrastructureFailure(new RuntimeException("envoltorio",
                new LoginRejectedException("PASSWORD_MISMATCH")));
        verify(store, never()).refund(any());
    }

    @Test void aRefundHappensOnceAndNeverCrossesRequests() {
        request();
        limits.resetUser(9L);
        limits.refundInfrastructureFailure(new AuditUnavailableException());
        limits.refundInfrastructureFailure(new AuditUnavailableException());
        verify(store, times(1)).refund(any());
        reset(store);
        request();
        limits.refundInfrastructureFailure(new AuditUnavailableException());
        verify(store, never()).refund(any());
    }

    @Test void aRateLimitedReservationIsStillTrackedButNotRefundedOn429() {
        request();
        doThrow(new AuthenticationLimitException(429, 5)).when(store).acquire(any());
        try { limits.resetUser(9L); } catch (AuthenticationLimitException expected) { /* 429 */ }
        limits.refundInfrastructureFailure(new AuthenticationLimitException(429, 5));
        verify(store, never()).refund(any());
    }

    @Test void aStoreOutageNeverGivesBackWhatItDidNotConsume() {
        request();
        doThrow(new AuthenticationLimitException(503, 30)).when(store).acquire(any());
        try { limits.resetUser(9L); } catch (AuthenticationLimitException expected) { /* 503 */ }
        limits.refundInfrastructureFailure(new AuthenticationLimitException(503, 30));
        verify(store, never()).refund(any());
    }
}
