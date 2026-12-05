package com.morales.chemicallab.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.morales.chemicallab.entity.LogCategory;
import com.morales.chemicallab.entity.LogEventType;
import com.morales.chemicallab.entity.LogSeverity;
import com.morales.chemicallab.entity.SystemLog;
import com.morales.chemicallab.security.SessionPrincipal;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

import static com.morales.chemicallab.service.EvaluationRuntime.*;

/**
 * Archivado de evaluaciones y retiro de entregas del contrato institucional nativo.
 * <p>
 * Cada cierre es un comando idempotente con recibo y auditoría en la misma transacción. No borra ni
 * modifica entregas, destinatarios ni intentos: añade un hecho en {@code evaluation_runtime.closures}.
 * El bloqueo exclusivo del recurso lo serializa con la asignación y con el inicio de intentos (T10).
 * Un intento ya iniciado conserva el plazo fijado por el servidor (T05).
 */
@Service
public class EvaluationRuntimeClosures {
    public record Receipt(UUID operationId, String kind, long evaluationId, Long deliveryId, Instant closedAt) {}
    private record Request(String kind, long actor, long institution, long clazz, long evaluation, Long revision, Long delivery) {}

    static final String ARCHIVE = "ARCHIVE_NEW_AUTHORING";
    static final String WITHDRAW = "WITHDRAW_NEW_DELIVERY";
    private final EvaluationRuntime runtime;
    private final JdbcTemplate jdbc;
    private final AuditLogWriter audit;
    private final EntityManager entities;
    private final ObjectMapper json;

    public EvaluationRuntimeClosures(EvaluationRuntime runtime, JdbcTemplate jdbc, AuditLogWriter audit,
                                     EntityManager entities, ObjectMapper json) {
        this.runtime = runtime;
        this.jdbc = jdbc;
        this.audit = audit;
        this.entities = entities;
        this.json = json;
    }

    public Receipt archive(SessionPrincipal actor, long institution, long clazz, long evaluation, byte[] body) {
        UUID key = operation(body);
        requireInstalled();
        return runtime.unit(actor, institution, evaluation, true, key, () -> {
            Rights rights = runtime.rights(actor, institution, clazz);
            require(rights.teacher());
            // Same ownership rule as editing and publishing: author in the origin class, or a PUBLISH delegate.
            require(owner(jdbc.queryForList("""
                select (s.author_membership_id=? and s.author_account_id=? and s.origin_class_id=?)
                  or exists(select 1 from evaluation_runtime.faculties x where x.resource_id=s.id and x.institution_id=s.institution_id
                    and x.membership_id=? and x.faculty='PUBLISH' and x.revoked_at is null
                    and x.valid_from<=statement_timestamp() and statement_timestamp()<x.valid_until)
                from evaluation_runtime.resources s where s.id=? and s.institution_id=?
                """, Boolean.class, rights.membership(), actor.userId(), clazz, rights.membership(), evaluation, institution)));
            String request = runtime.encode(new Request("ARCHIVE", actor.userId(), institution, clazz, evaluation, null, null));
            Receipt replay = runtime.replay(actor, institution, clazz, key, ARCHIVE, request, Receipt.class);
            if (replay != null) return replay;
            if (Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from evaluation_runtime.closures where kind='ARCHIVE' and resource_id=?)",
                Boolean.class, evaluation))) throw conflict();
            runtime.begin(actor, institution, clazz, evaluation, key, ARCHIVE, request);
            Instant at = jdbc.queryForObject("""
                insert into evaluation_runtime.closures(kind,resource_id,institution_id,class_id,operation_id)
                values('ARCHIVE',?,?,?,?) returning closed_at
                """, java.sql.Timestamp.class, evaluation, institution, clazz, key).toInstant();
            var receipt = new Receipt(key, "ARCHIVE", evaluation, null, at);
            seal(actor, ARCHIVE, LogEventType.EVALUATION_ARCHIVED, evaluation, key, receipt);
            require(runtime.rights(actor, institution, clazz).teacher());
            return receipt;
        });
    }

    public Receipt withdraw(SessionPrincipal actor, long institution, long clazz, long evaluation, long revision,
                            long delivery, byte[] body) {
        UUID key = operation(body);
        requireInstalled();
        return runtime.unit(actor, institution, evaluation, true, key, () -> {
            Rights rights = runtime.rights(actor, institution, clazz);
            require(rights.teacher());
            // Same rule as assigning: the author's membership or an ASSIGN delegate, within the delivery's own class.
            require(owner(jdbc.queryForList("""
                select (s.author_membership_id=? and s.author_account_id=?)
                  or exists(select 1 from evaluation_runtime.faculties x where x.resource_id=s.id and x.institution_id=s.institution_id
                    and x.membership_id=? and x.faculty='ASSIGN' and x.revoked_at is null
                    and x.valid_from<=statement_timestamp() and statement_timestamp()<x.valid_until)
                from evaluation_runtime.deliveries d join evaluation_runtime.resources s on s.id=d.resource_id
                where d.id=? and d.resource_id=? and d.revision_id=? and d.institution_id=? and d.class_id=?
                """, Boolean.class, rights.membership(), actor.userId(), rights.membership(), delivery, evaluation, revision,
                institution, clazz)));
            String request = runtime.encode(new Request("WITHDRAW", actor.userId(), institution, clazz, evaluation, revision, delivery));
            Receipt replay = runtime.replay(actor, institution, clazz, key, WITHDRAW, request, Receipt.class);
            if (replay != null) return replay;
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select 1 from evaluation_runtime.closures
                  where (kind='WITHDRAW' and delivery_id=?) or (kind='ARCHIVE' and resource_id=?))
                """, Boolean.class, delivery, evaluation))) throw conflict();
            runtime.begin(actor, institution, clazz, evaluation, key, WITHDRAW, request);
            Instant at = jdbc.queryForObject("""
                insert into evaluation_runtime.closures(kind,resource_id,institution_id,class_id,delivery_id,revision_id,operation_id)
                values('WITHDRAW',?,?,?,?,?,?) returning closed_at
                """, java.sql.Timestamp.class, evaluation, institution, clazz, delivery, revision, key).toInstant();
            var receipt = new Receipt(key, "WITHDRAW", evaluation, delivery, at);
            seal(actor, WITHDRAW, LogEventType.EVALUATION_UPDATED, evaluation, key, receipt);
            require(runtime.rights(actor, institution, clazz).teacher());
            return receipt;
        });
    }

    /** Exactly one row that grants the faculty; an unknown or foreign identifier is a 403, never a 404 or 503. */
    private static boolean owner(java.util.List<Boolean> rows) {
        return rows.size() == 1 && Boolean.TRUE.equals(rows.get(0));
    }

    private void requireInstalled() {
        if (!runtime.closures()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Operación no habilitada.");
    }

    private void seal(SessionPrincipal actor, String action, LogEventType type, long evaluation, UUID id, Object result) {
        var event = SystemLog.builder().category(LogCategory.EVALUATION).eventType(type).severity(LogSeverity.INFO)
            .actorUserId(actor.userId()).actorRole(actor.role()).targetType("ContextResolution").targetId(evaluation)
            .action(action).description(action).outcome("SUCCESS").correlationId(id).build();
        audit.persist(event);
        entities.flush();
        jdbc.execute("set local synchronous_commit=on");
        runtime.finish(id, evaluation, result, event.getId());
    }

    private UUID operation(byte[] body) {
        try {
            JsonNode data = json.readTree(body);
            if (data == null || !data.isObject() || data.size() != 1 || !data.path("operationId").isTextual()) throw invalid();
            String key = data.path("operationId").textValue();
            if (!key.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw invalid();
            return UUID.fromString(key);
        } catch (IOException failure) {
            throw invalid();
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Solicitud de cierre no válida.");
    }
}
