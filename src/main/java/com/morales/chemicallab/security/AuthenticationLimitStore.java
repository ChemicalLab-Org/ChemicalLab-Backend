package com.morales.chemicallab.security;

import com.morales.chemicallab.exception.AuthenticationLimitException;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;

/** Shared PostgreSQL counters, committed before controller/account transactions start. */
@Component
public class AuthenticationLimitStore {
    public record Bucket(String key, int limit, int seconds) { }
    static final int CAPACITY = 50_000;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final int statementTimeoutMs;
    private final int lockTimeoutMs;

    /** Defaults are the local-database values; slow environments widen them through app.timeouts.auth-limits-*. */
    @org.springframework.beans.factory.annotation.Autowired
    public AuthenticationLimitStore(JdbcTemplate jdbc, PlatformTransactionManager manager,
            @org.springframework.beans.factory.annotation.Value("${app.timeouts.auth-limits-tx-seconds:3}") int transactionSeconds,
            @org.springframework.beans.factory.annotation.Value("${app.timeouts.auth-limits-statement-ms:1500}") int statementTimeoutMs,
            @org.springframework.beans.factory.annotation.Value("${app.timeouts.auth-limits-lock-ms:1000}") int lockTimeoutMs) {
        this.jdbc = jdbc;
        this.statementTimeoutMs = statementTimeoutMs;
        this.lockTimeoutMs = lockTimeoutMs;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(transactionSeconds);
    }

    public AuthenticationLimitStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this(jdbc, manager, 3, 1500, 1000);
    }

    public void acquire(List<Bucket> buckets) {
        long delay = consume(buckets, false);
        // Throw after commit: failed attempts must not disappear with the caller's rollback.
        if (delay > 0) throw new AuthenticationLimitException(429, delay);
    }

    /**
     * Gives back one attempt per bucket after an infrastructure failure (no validation outcome reached the user).
     * Best effort and bounded by the same short timeouts: if the store is unreachable the attempt stays counted,
     * which errs on the safe side. Never raises above the original reservation or below zero.
     */
    public void refund(java.util.Collection<Bucket> buckets) {
        if (buckets.isEmpty()) return;
        try {
            transaction.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL statement_timeout = '" + statementTimeoutMs + "ms'");
                jdbc.execute("SET LOCAL lock_timeout = '" + lockTimeoutMs + "ms'");
                jdbc.execute("SELECT pg_advisory_xact_lock(14004001)");
                long now = jdbc.queryForObject("SELECT floor(extract(epoch from clock_timestamp()) * 1000)::bigint", Long.class);
                for (Bucket bucket : new java.util.LinkedHashSet<>(buckets)) {
                    jdbc.update("UPDATE authentication_limits SET attempts = attempts - 1 WHERE bucket = ? AND expires_at > ? AND attempts > 0",
                            bucket.key(), now);
                }
                jdbc.update("DELETE FROM authentication_limits WHERE attempts <= 0 AND bucket = ANY (?)",
                        (java.sql.PreparedStatement ps) -> ps.setArray(1, ps.getConnection().createArrayOf("varchar",
                                buckets.stream().map(Bucket::key).distinct().toArray())));
            });
        } catch (RuntimeException ex) {
            LoggerFactory.getLogger(getClass()).warn("Authentication limit refund unavailable ({})", ex.getClass().getSimpleName());
        }
    }

    /** An internal authentication budget must never expose its expiry or saturation. */
    public boolean allowLogin(Bucket bucket) {
        return consume(List.of(bucket), true) == 0;
    }

    private long consume(List<Bucket> buckets, boolean concealed) {
        long delay;
        try {
            delay = transaction.execute(status -> {
                jdbc.execute("SET LOCAL statement_timeout = '" + statementTimeoutMs + "ms'");
                jdbc.execute("SET LOCAL lock_timeout = '" + lockTimeoutMs + "ms'");
                // One short critical section, never held while hashing or locking an account.
                jdbc.execute("SELECT pg_advisory_xact_lock(14004001)");
                long now = jdbc.queryForObject("SELECT floor(extract(epoch from clock_timestamp()) * 1000)::bigint", Long.class);
                return acquireAt(buckets, now, concealed);
            });
        } catch (RuntimeException ex) {
            // No SQL values, identifiers, secrets or driver exception text in diagnostics.
            LoggerFactory.getLogger(getClass()).warn("Authentication limits unavailable ({})", ex.getClass().getSimpleName());
            throw new AuthenticationLimitException(503, 30);
        }
        return delay;
    }

    long acquireAt(List<Bucket> buckets, long now) {
        return acquireAt(buckets, now, false);
    }

    long acquireAt(List<Bucket> buckets, long now, boolean concealed) {
        jdbc.update("DELETE FROM authentication_limits WHERE bucket IN (SELECT bucket FROM authentication_limits WHERE expires_at <= ? ORDER BY expires_at LIMIT 256)", now);
        long delay = 0;
        for (Bucket bucket : buckets) {
            var rows = jdbc.query("SELECT attempts, expires_at FROM authentication_limits WHERE bucket = ?",
                    (rs, row) -> new long[]{rs.getInt(1), rs.getLong(2)}, bucket.key());
            if (!rows.isEmpty() && rows.get(0)[1] > now && rows.get(0)[0] >= bucket.limit()) {
                delay = Math.max(1, (rows.get(0)[1] - now + 999) / 1000);
                if (!concealed) return delay;
            }
            // Concealed budgets do the same queries/write on admission and saturation,
            // for resolved accounts and synthetic missing identities alike.
            long size = concealed || rows.isEmpty()
                    ? jdbc.queryForObject("SELECT count(*) FROM authentication_limits", Long.class) : 0;
            if ((concealed || rows.isEmpty()) && size >= CAPACITY) {
                throw new IllegalStateException("Counter capacity reached");
            }
            jdbc.update("""
                    INSERT INTO authentication_limits(bucket, attempts, expires_at) VALUES (?, 1, ?)
                    ON CONFLICT (bucket) DO UPDATE SET
                      attempts = CASE WHEN authentication_limits.expires_at <= ? THEN 1 ELSE LEAST(authentication_limits.attempts + 1, ?) END,
                      expires_at = CASE WHEN authentication_limits.expires_at <= ? THEN EXCLUDED.expires_at ELSE authentication_limits.expires_at END
                    """, bucket.key(), now + bucket.seconds() * 1000L, now, bucket.limit(), now);
        }
        return delay;
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void cleanup() {
        try {
            jdbc.update("DELETE FROM authentication_limits WHERE bucket IN (SELECT bucket FROM authentication_limits WHERE expires_at <= floor(extract(epoch from clock_timestamp()) * 1000)::bigint ORDER BY expires_at LIMIT 5000)");
        } catch (RuntimeException ex) {
            LoggerFactory.getLogger(getClass()).warn("Authentication limit cleanup unavailable");
        }
    }
}
