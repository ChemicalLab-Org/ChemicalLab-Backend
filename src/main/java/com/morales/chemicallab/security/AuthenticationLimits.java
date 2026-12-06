package com.morales.chemicallab.security;

import com.morales.chemicallab.dto.LoginRequest;
import com.morales.chemicallab.repository.*;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static com.morales.chemicallab.security.AuthenticationLimitStore.Bucket;

@Component
@RequiredArgsConstructor
public class AuthenticationLimits {
    public record LoginBudget(String identifier, Long accountId, boolean allowed) { }
    private final AuthenticationLimitStore store;
    private final ClientOriginResolver origins;
    private final UserAccountRepository users;
    private final StudentProfileRepository students;
    /** Buckets this request has already consumed, so an infrastructure failure can give them back. */
    static final String RESERVED = AuthenticationLimits.class.getName() + ".reserved";

    public void request(HttpServletRequest request) {
        var buckets = new ArrayList<>(List.of(new Bucket("global:second", 20, 1), new Bucket("global:minute", 300, 60),
                bucket("origin", origins.resolve(request), 300, 900)));
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof SessionPrincipal principal) {
            buckets.add(bucket("actor", principal.userId().toString(), 60, 900));
        }
        reserve(buckets);
    }

    public LoginBudget login(LoginRequest request) {
        String identifier = request.usernameOrEmail().trim();
        reserve(List.of(bucket("identifier", identifier, 10, 900)));
        var account = users.findByUsername(identifier);
        if (identifier.contains("@")) {
            var email = users.findByEmail(identifier);
            if (account.isEmpty()) account = email;
        }
        Long id = account.map(user -> user.getId()).orElse(null);
        return new LoginBudget(identifier, id, allowLogin(identifier, id));
    }

    private boolean allowLogin(String identifier, Long accountId) {
        // A synthetic bucket keeps absent identities on the same storage path.
        // Only the identifier/origin/global limits above may produce a public 429.
        Bucket bucket = accountId == null
                ? bucket("login-missing", identifier, 10, 900)
                : bucket("login-account", accountId.toString(), 10, 900);
        boolean allowed = store.allowLogin(bucket);
        remember(List.of(bucket));
        return allowed;
    }

    public void change() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof SessionPrincipal principal) {
            reserve(List.of(bucket("change-account", principal.userId().toString(), 5, 900)));
        }
    }

    public void resetUser(Long id) { reserve(List.of(bucket("reset-account", id.toString(), 5, 900))); }
    public void resetStudent(Long id) {
        // Use the account ID so admin and teacher routes share the same target limit.
        var student = students.findById(id);
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (student.isPresent() && authentication != null
                && authentication.getPrincipal() instanceof SessionPrincipal principal
                && student.get().getTeacher().getUser().getId().equals(principal.userId())) {
            resetUser(student.get().getUser().getId());
        }
        else reserve(List.of(bucket("reset-missing-student", id.toString(), 5, 900)));
    }

    /**
     * Only buckets that were really consumed are tracked. A 503 from the store means its transaction rolled back,
     * so nothing was consumed and nothing may be given back (that would erase another request's attempt).
     */
    private void reserve(List<Bucket> buckets) {
        try { store.acquire(buckets); }
        catch (com.morales.chemicallab.exception.AuthenticationLimitException ex) {
            if (ex.status() == 429) remember(buckets);
            throw ex;
        }
        remember(buckets);
    }

    private static void remember(List<Bucket> buckets) {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes == null) return;
        @SuppressWarnings("unchecked")
        var reserved = (List<Bucket>) attributes.getAttribute(RESERVED, RequestAttributes.SCOPE_REQUEST);
        if (reserved == null) attributes.setAttribute(RESERVED, reserved = new ArrayList<>(), RequestAttributes.SCOPE_REQUEST);
        reserved.addAll(buckets);
    }

    /**
     * Gives back what this request consumed when it failed for infrastructure reasons (audit evidence, database,
     * transaction or limit store unavailable). Only attempts that reached a validation outcome stay counted.
     * Wrong passwords (401), rejected input (400/409) and rate limits (429) are not infrastructure failures.
     */
    public void refundInfrastructureFailure(Throwable failure) {
        if (!infrastructure(failure)) return;
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes == null) return;
        @SuppressWarnings("unchecked")
        var reserved = (List<Bucket>) attributes.getAttribute(RESERVED, RequestAttributes.SCOPE_REQUEST);
        if (reserved == null || reserved.isEmpty()) return;
        attributes.removeAttribute(RESERVED, RequestAttributes.SCOPE_REQUEST);
        store.refund(reserved);
    }

    static boolean infrastructure(Throwable failure) {
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
        boolean infra = false;
        for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof com.morales.chemicallab.exception.LoginRejectedException
                    || t instanceof com.morales.chemicallab.exception.CurrentPasswordInvalidException
                    || t instanceof IllegalArgumentException
                    || t instanceof org.springframework.security.core.AuthenticationException
                    || t instanceof jakarta.persistence.EntityNotFoundException
                    || com.morales.chemicallab.security.storage.StorageErrors.quota(t)) return false;
            if (t instanceof com.morales.chemicallab.exception.AuthenticationLimitException limit) {
                if (limit.status() == 429) return false;
                infra = true;
            }
            infra |= t instanceof com.morales.chemicallab.security.audit.AuditUnavailableException
                    || t instanceof org.springframework.dao.DataAccessException
                    || t instanceof org.springframework.transaction.TransactionException
                    || t instanceof jakarta.persistence.PersistenceException
                    || t instanceof java.sql.SQLException;
        }
        return infra;
    }

    static Bucket bucket(String scope, String identity, int limit, int seconds) {
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
            return new Bucket(scope + ":" + digest, limit, seconds);
        } catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
}
