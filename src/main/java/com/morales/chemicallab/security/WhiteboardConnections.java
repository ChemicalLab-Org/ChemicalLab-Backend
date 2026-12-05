package com.morales.chemicallab.security;

import com.morales.chemicallab.agreement.AgreementService;
import com.morales.chemicallab.security.limits.AccountTrafficLimits;
import com.morales.chemicallab.security.limits.InputRejectedException;
import com.morales.chemicallab.security.limits.TransportLimits;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Transport registry only: authorization data is never cached here as a permission decision. */
@Component
@RequiredArgsConstructor
public class WhiteboardConnections {
    public static final long VALIDATION_DEADLINE_MS = 5000;
    /** Suscripción al canal de avisos de la sección (0 es la cola de errores propia y >0 una pizarra). */
    public static final long SECTION = -1;
    private final AccountSessionService sessions;
    private final WhiteboardRealtimeAccess access;
    private final TransportLimits limits;
    private final AccountTrafficLimits traffic;
    private final com.morales.chemicallab.service.InstitutionalWhiteboardAccess institutional;
    private final AgreementService agreements;
    private final com.morales.chemicallab.subscription.SubscriptionLedger subscriptions;
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "whiteboard-watchdog"));
    private final ThreadPoolExecutor validators = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), r -> daemon(r, "whiteboard-validation"));

    private static Thread daemon(Runnable task, String name) { var t = new Thread(task, name); t.setDaemon(true); return t; }

    static final class Connection {
        final WebSocketSession socket;
        final Map<String, Long> subscriptions = new ConcurrentHashMap<>(); // 0 = own error queue
        final Set<Long> targets = ConcurrentHashMap.newKeySet();
        final AtomicBoolean validating = new AtomicBoolean();
        final AtomicBoolean ready = new AtomicBoolean();
        volatile SessionPrincipal principal;
        volatile WhiteboardScope.Target target;
        volatile long validatedAt = System.nanoTime();
        volatile long attemptedAt;
        volatile Future<?> validation;
        Connection(WebSocketSession socket) { this.socket = socket; }
    }

    @PostConstruct void start() { watchdog.scheduleAtFixedRate(this::sweep, 250, 250, TimeUnit.MILLISECONDS); }
    @PreDestroy void stop() {
        watchdog.shutdownNow();
        List.copyOf(connections.keySet()).forEach(id -> close(id, 4503, "VALIDATION_UNAVAILABLE"));
        validators.shutdownNow();
    }

    public WebSocketHandler decorate(WebSocketHandler delegate) {
        return new WebSocketHandlerDecorator(delegate) {
            @Override public void afterConnectionEstablished(WebSocketSession socket) throws Exception {
                if (socket instanceof org.springframework.web.socket.adapter.NativeWebSocketSession) {
                    // Both StandardWebSocketSession and WebSocketServerSockJsSession delegate to the native buffer.
                    socket.setTextMessageSizeLimit(limits.getStompBytes() * 2);
                    socket.setBinaryMessageSizeLimit(limits.getStompBytes());
                }
                synchronized (WhiteboardConnections.this) {
                    if (connections.size() >= limits.getConnections()) { socket.close(new CloseStatus(4429, "CONNECTION_LIMIT")); return; }
                    connections.put(socket.getId(), new Connection(socket));
                }
                try { super.afterConnectionEstablished(socket); }
                catch (Exception ex) { remove(socket.getId()); throw ex; }
            }
            @Override public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) throws Exception {
                remove(socket.getId());
                super.afterConnectionClosed(socket, status);
            }
        };
    }

    public synchronized void authenticated(String id, SessionPrincipal principal) {
        register(id, principal, null);
    }

    public void authenticated(String id, SessionPrincipal principal, String requested) {
        if (!institutional.installed()) {
            if (requested != null) throw new AccessDeniedException("PROTOCOL_REJECTED");
            checkAgreements(principal, null);
            authenticated(id, principal);
            return;
        }
        var target = WhiteboardScope.parse(requested);
        checkAgreements(principal, target);
        institutional.observe(principal, target, true);
        register(id, principal, target);
    }

    private synchronized void register(String id, SessionPrincipal principal, WhiteboardScope.Target target) {
        Connection connection = require(id);
        if (connection.principal != null) throw new AccessDeniedException("PROTOCOL_REJECTED");
        if (connections.values().stream().filter(c -> c.principal != null && c.principal.userId().equals(principal.userId())).count() >= limits.getAccountConnections())
            throw new InputRejectedException(429, "CONNECTION_LIMIT", "Demasiadas conexiones para esta cuenta.");
        connection.target = target;
        connection.principal = principal;
        connection.validatedAt = System.nanoTime();
    }

    public SessionPrincipal validate(String id) {
        SessionPrincipal principal = principal(id);
        sessions.revalidate(principal);
        var target = target(id);
        checkAgreements(principal, target);
        if (target != null) institutional.observe(principal, target, true);
        return principal;
    }

    public WhiteboardScope.Target target(String id) { return require(id).target; }

    public void ready(String id) {
        var connection = require(id);
        var target = connection.target;
        if (target == null || target.section() || !connection.subscriptions.containsValue(target.board())
            || !connection.subscriptions.containsValue(0L) || !connection.ready.compareAndSet(false, true)) {
            throw new AccessDeniedException("PROTOCOL_REJECTED");
        }
    }

    public SessionPrincipal principal(String id) {
        return principal(require(id));
    }

    private static SessionPrincipal principal(Connection connection) {
        var principal = connection.principal;
        if (principal == null) throw new AccessDeniedException("CONNECT_REQUIRED");
        return principal;
    }

    public void observe(String id, long board) {
        if (target(id) != null) throw new AccessDeniedException("PROTOCOL_REJECTED");
        var principal = validate(id);
        access.observe(principal, board);
        synchronized (this) {
            var connection = require(id);
            if (!connection.targets.contains(board) && connection.targets.size() >= limits.getConnectionTargets())
                throw new InputRejectedException(429, "SUBSCRIPTION_LIMIT", "Demasiados destinos abiertos.");
            connection.targets.add(board);
        }
    }

    public synchronized void subscribe(String id, String subscription, long board) {
        var connection = require(id);
        long count = connections.values().stream().filter(c -> c.principal != null && c.principal.userId().equals(connection.principal.userId()))
                .mapToLong(c -> c.subscriptions.size()).sum();
        if (count >= limits.getAccountSubscriptions() || connection.subscriptions.containsValue(board))
            throw new InputRejectedException(429, "SUBSCRIPTION_LIMIT", "Demasiadas suscripciones o destino repetido.");
        if (subscription != null && subscription.length() > 100) throw new AccessDeniedException("PROTOCOL_REJECTED");
        if (subscription == null || subscription.isBlank() || require(id).subscriptions.putIfAbsent(subscription, board) != null)
            throw new AccessDeniedException("PROTOCOL_REJECTED");
    }
    public synchronized void unsubscribe(String id, String subscription) {
        if (subscription == null || require(id).subscriptions.remove(subscription) == null)
            throw new AccessDeniedException("PROTOCOL_REJECTED");
    }
    public boolean delivery(String id, String subscription, String destination, Long participantAudience) {
        var connection = require(id);
        var principal = principal(connection);
        sessions.revalidate(principal);
        var target = connection.target;
        checkAgreements(principal, target);
        if (target != null) institutional.observe(principal, target, false);
        Long board = subscription == null ? null : connection.subscriptions.get(subscription);
        if (board == null) throw new AccessDeniedException("PROTOCOL_REJECTED");
        if (board > 0) {
            if (target == null) {
                if (!("/topic/whiteboards/" + board).equals(destination)) throw new AccessDeniedException("PROTOCOL_REJECTED");
                access.observe(principal, board);
            } else if (target.board() != board || !target.topic().equals(destination)) {
                throw new AccessDeniedException("PROTOCOL_REJECTED");
            }
        } else if (board == SECTION) {
            if (target == null || !target.section() || !target.topic().equals(destination))
                throw new AccessDeniedException("PROTOCOL_REJECTED");
        } else if (destination == null || !destination.startsWith("/queue/whiteboard-errors-user")) {
            throw new AccessDeniedException("PROTOCOL_REJECTED");
        }
        // Audience and authorization must refer to the same registered connection.
        return (participantAudience == null || includesParticipantEvent(connection, participantAudience))
            && connections.get(id) == connection;
    }

    public boolean includesParticipantEvent(String id, long account) {
        return includesParticipantEvent(require(id), account);
    }

    private static boolean includesParticipantEvent(Connection connection, long account) {
        return connection.target != null && !connection.target.section()
            && (connection.target.scope().teacher() || principal(connection).userId() == account);
    }

    private void checkAgreements(SessionPrincipal principal, WhiteboardScope.Target target) {
        Long institution = target == null ? null : target.scope().institution();
        if (agreements.requiredOutstanding(principal.userId(), institution)) {
            throw new AccessDeniedException("AGREEMENTS_REQUIRED");
        }
        if (institution != null && subscriptions.blocked(institution)) {
            throw new AccessDeniedException("INSTITUTION_SUBSCRIPTION_REQUIRED");
        }
        if (agreements.academicHold(principal.userId(), institution)) {
            throw new AccessDeniedException("ACADEMIC_AUTHORIZATION_REQUIRED");
        }
    }

    public void reject(String id, Exception error) {
        if (error instanceof InputRejectedException) close(id, 4429, "TRAFFIC_LIMIT");
        else if (error instanceof AuthenticationException) close(id, 4001, "SESSION_INVALID");
        else if (error instanceof AccessDeniedException) close(id, 4003, switch (error.getMessage()) {
            case "BOARD_ACCESS_LOST", "AGREEMENTS_REQUIRED", "ACADEMIC_AUTHORIZATION_REQUIRED",
                    "INSTITUTION_SUBSCRIPTION_REQUIRED" -> error.getMessage();
            default -> "PROTOCOL_REJECTED";
        });
        else close(id, 4503, "VALIDATION_UNAVAILABLE");
    }
    public void close(String id, int code, String reason) {
        if (id == null) return;
        Connection connection = connections.remove(id); // blocks traffic before transport close
        if (connection == null) return;
        cancel(connection);
        try { connection.socket.close(new CloseStatus(code, reason)); }
        catch (Exception ignored) { /* registry is already closed; never restore access */ }
    }
    public void remove(String id) {
        if (id == null) return;
        Connection connection = connections.remove(id);
        if (connection != null) cancel(connection);
    }
    private void cancel(Connection connection) {
        connection.subscriptions.clear(); connection.targets.clear();
        // A validator may close its own connection. Interrupting it can abort the SockJS close frame.
        if (connection.validation != null) connection.validation.cancel(false);
        validators.purge();
    }
    private Connection require(String id) {
        Connection connection = id == null ? null : connections.get(id);
        if (connection == null) throw new AccessDeniedException("CONNECT_REQUIRED");
        if (System.nanoTime() - connection.validatedAt > TimeUnit.MILLISECONDS.toNanos(VALIDATION_DEADLINE_MS)) {
            close(id, 4503, "VALIDATION_UNAVAILABLE");
            throw new AccessDeniedException("VALIDATION_UNAVAILABLE");
        }
        return connection;
    }
    private void sweep() {
        traffic.expire();
        long now = System.nanoTime();
        connections.forEach((id, connection) -> {
            if (now - connection.validatedAt > TimeUnit.MILLISECONDS.toNanos(VALIDATION_DEADLINE_MS)) {
                close(id, 4503, "VALIDATION_UNAVAILABLE"); return;
            }
            if (connection.principal == null || now - connection.attemptedAt < TimeUnit.SECONDS.toNanos(1)
                    || !connection.validating.compareAndSet(false, true)) return;
            connection.attemptedAt = now;
            try {
                connection.validation = validators.submit(() -> {
                    long started = System.nanoTime();
                    try {
                        validate(id);
                        for (long board : connection.targets) access.observe(connection.principal, board);
                        connection.validatedAt = started;
                    } catch (Exception ex) { reject(id, ex); }
                    finally { connection.validating.set(false); }
                });
            } catch (RejectedExecutionException ex) { close(id, 4503, "VALIDATION_UNAVAILABLE"); }
        });
    }
    public int size() { return connections.size(); }
}
