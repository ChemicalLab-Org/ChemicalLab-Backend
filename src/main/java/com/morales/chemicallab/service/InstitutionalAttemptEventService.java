package com.morales.chemicallab.service;

import com.morales.chemicallab.dto.AttemptEventSummaryResponse;
import com.morales.chemicallab.dto.InstitutionalAttemptTrace;
import com.morales.chemicallab.dto.InstitutionalEvaluationRead;
import com.morales.chemicallab.dto.NewEvaluationExecution;
import com.morales.chemicallab.dto.RegisterAttemptEventRequest;
import com.morales.chemicallab.entity.AttemptEventType;
import com.morales.chemicallab.entity.AttemptTool;
import com.morales.chemicallab.entity.LogEventType;
import com.morales.chemicallab.entity.LogSeverity;
import com.morales.chemicallab.security.SessionPrincipal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Trazabilidad de los intentos institucionales (NEW_V1), equivalente a la del recorrido original.
 * <p>
 * Los eventos viven en {@code evaluation_runtime.attempt_events} (contrato {@code db/runtime/traces-v1.sql}), fuera
 * del catálogo congelado de T11-B10. Registrar exige el intento propio, en curso y dentro de su plazo de servidor
 * (T05): la autorización la resuelve {@link NewEvaluationExecutionService} con la misma regla que la lectura del
 * intento propio, y el disparador de la tabla lo vuelve a comprobar. Leer exige poder revisar el intento como
 * docente de la sección. Los hitos (inicio, envío, salida) los registra el servidor tras cada operación; el cliente
 * nunca puede enviarlos. Cada incidencia registrada queda auditada en la misma transacción.
 */
@Service
public class InstitutionalAttemptEventService {
    private static final Logger log = LoggerFactory.getLogger(InstitutionalAttemptEventService.class);
    /** El mismo tipo repetido dentro de esta ventana es el mismo hecho (reintento o doble disparo del navegador). */
    static final int THROTTLE_SECONDS = 2;
    /** Tope por intento: más allá no se registra (la respuesta lo indica con recorded=false). */
    static final long MAX_EVENTS_PER_ATTEMPT = 500;
    private static final Set<String> EXIT = Set.of("TAB_HIDDEN", "WINDOW_BLUR");
    private static final Set<String> RETURN = Set.of("TAB_VISIBLE", "WINDOW_FOCUS");
    private static final Set<String> FOCUS = Set.of("TAB_HIDDEN", "TAB_VISIBLE", "WINDOW_BLUR", "WINDOW_FOCUS");
    private static final Set<String> TOOLS = Set.of("TOOL_OPENED", "TOOL_RETURNED");
    private static final Set<AttemptEventType> SERVER_ONLY = EnumSet.of(AttemptEventType.ATTEMPT_STARTED,
            AttemptEventType.ATTEMPT_SUBMITTED, AttemptEventType.TIME_EXPIRED, AttemptEventType.ATTEMPT_EXITED);
    private static final String TABLE = "evaluation_runtime.attempt_events";

    /** Alcance del intento en la ruta institucional. */
    public record Scope(long institution, long clazz, long evaluation, long delivery, long revision, long attempt) {}

    private final NewEvaluationExecutionService execution;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final AuditLogService audit;
    private volatile Boolean installed;

    public InstitutionalAttemptEventService(NewEvaluationExecutionService execution, JdbcTemplate jdbc,
                                            PlatformTransactionManager transactions, AuditLogService audit) {
        this.execution = execution;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.audit = audit;
    }

    /** traces-v1.sql instalado. Sin él la trazabilidad responde vacía y no se registra nada. */
    boolean installed() {
        Boolean state = installed;
        if (state != null) return state;
        state = Boolean.TRUE.equals(jdbc.queryForObject("select to_regclass('" + TABLE + "') is not null", Boolean.class));
        installed = state;
        return state;
    }

    public AttemptEventSummaryResponse record(SessionPrincipal actor, Scope scope, RegisterAttemptEventRequest request) {
        AttemptEventType type = request.eventType();
        if (type == null || SERVER_ONLY.contains(type)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ese tipo de evento lo registra el sistema.");
        }
        // Intento propio de la sección y entrega de la ruta; si no, la lectura ya responde 403/404.
        var own = (NewEvaluationExecution.Attempt) read(actor, scope, scope.attempt(), "own");
        Instant now = Instant.now();
        if (!"IN_PROGRESS".equals(own.status()) || (own.deadline() != null && !now.isBefore(own.deadline()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "El intento ya no está en curso.");
        }
        if (FOCUS.contains(type.name()) && !trackTabExit(actor, scope)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "La detección de salida de pestaña no está activada para esta evaluación.");
        }
        if (!installed()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String description = trim(request.description());
        String metadata = metadata(TOOLS.contains(type.name()) ? request.tool() : null, request.source());
        return transaction.execute(status -> {
            // Serializa los registros del mismo intento: el tope y la deduplicación no se pueden saltar en paralelo.
            jdbc.queryForObject("select pg_advisory_xact_lock(?::bigint)", Object.class, lockKey(scope.attempt()));
            boolean duplicate = Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from " + TABLE
                    + " where attempt_id=? and event_type=? and occurred_at>clock_timestamp()-make_interval(secs=>?))",
                    Boolean.class, scope.attempt(), type.name(), THROTTLE_SECONDS));
            boolean recorded = !duplicate && count(scope.attempt(), null) < MAX_EVENTS_PER_ATTEMPT;
            if (recorded) {
                insert(scope, actor.userId(), type.name(), description, metadata, null);
                audit.recordEvent(LogEventType.EVALUATION_ATTEMPT_EVENT_RECORDED, LogSeverity.INFO, "InstitutionalAttempt",
                        scope.attempt(), null, type.name(), type.name(), "type=" + type.name() + ";class=" + scope.clazz());
            }
            return new AttemptEventSummaryResponse(scope.attempt(), recorded, count(scope.attempt(), null),
                    count(scope.attempt(), EXIT));
        });
    }

    /**
     * Hito del ciclo de vida tras una operación ya confirmada (inicio, envío o salida). Se registra una sola vez por
     * intento (índice único), también ante reintentos de la misma operación. Un fallo aquí nunca deshace la operación
     * académica: ya quedó confirmada y auditada por su propio comando.
     */
    public void lifecycle(SessionPrincipal actor, Scope scope, AttemptEventType type, Instant at) {
        try {
            if (!installed()) return;
            String metadata = type == AttemptEventType.ATTEMPT_STARTED ? "trackTabExit=" + trackTabExit(actor, scope) : null;
            jdbc.update("insert into " + TABLE + "(institution_id,class_id,resource_id,delivery_id,revision_id,attempt_id,"
                    + "account_id,event_type,metadata,occurred_at) values(?,?,?,?,?,?,?,?,?,?) "
                    + "on conflict (attempt_id,event_type) where event_type in "
                    + "('ATTEMPT_STARTED','ATTEMPT_SUBMITTED','TIME_EXPIRED','ATTEMPT_EXITED') do nothing",
                    scope.institution(), scope.clazz(), scope.evaluation(), scope.delivery(), scope.revision(), scope.attempt(),
                    actor.userId(), type.name(), metadata, Timestamp.from(at == null ? Instant.now() : at));
        } catch (RuntimeException ex) {
            log.warn("No se registró el hito {} del intento institucional {}", type, scope.attempt(), ex);
        }
    }

    public InstitutionalAttemptTrace.Trace trace(SessionPrincipal actor, Scope scope, int page, int size) {
        // Solo quien puede revisar el intento (docente de la sección con la facultad vigente).
        var review = (NewEvaluationExecution.Review) read(actor, scope, scope.attempt(), "review");
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        if (!installed()) {
            return new InstitutionalAttemptTrace.Trace(scope.attempt(), review.status(), null, review.submittedAt(), null,
                    false, 0, 0, 0, 0, List.of(), List.of(), safePage, safeSize, 0, 0);
        }
        String where = " where institution_id=? and class_id=? and resource_id=? and delivery_id=? and attempt_id=?";
        Object[] key = {scope.institution(), scope.clazz(), scope.evaluation(), scope.delivery(), scope.attempt()};
        List<InstitutionalAttemptTrace.Event> events = jdbc.query("select id,event_type,description,metadata,occurred_at from "
                + TABLE + where + " order by occurred_at,id limit ? offset ?",
                (rs, n) -> new InstitutionalAttemptTrace.Event(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getTimestamp(5).toInstant()),
                append(key, safeSize, (long) safePage * safeSize));
        long total = Objects.requireNonNull(jdbc.queryForObject("select count(*) from " + TABLE + where, Long.class, key));
        var started = jdbc.query("select occurred_at,metadata from " + TABLE + " where attempt_id=? and event_type='ATTEMPT_STARTED'",
                (rs, n) -> Map.entry(rs.getTimestamp(1).toInstant(), Objects.toString(rs.getString(2), "")), scope.attempt());
        Instant startedAt = started.isEmpty() ? null : started.get(0).getKey();
        boolean track = (!started.isEmpty() && "trackTabExit=true".equals(started.get(0).getValue()))
                || count(scope.attempt(), FOCUS) > 0;
        Instant submittedAt = review.submittedAt();
        Long used = startedAt != null && submittedAt != null ? Duration.between(startedAt, submittedAt).toSeconds() : null;
        List<String> tools = jdbc.queryForList("select distinct split_part(substr(metadata,6),';',1) from " + TABLE
                + " where attempt_id=? and event_type='TOOL_OPENED' and metadata like 'tool=%' order by 1", String.class, scope.attempt());
        int pages = (int) ((total + safeSize - 1) / safeSize);
        return new InstitutionalAttemptTrace.Trace(scope.attempt(), review.status(), startedAt, submittedAt, used, track, total,
                count(scope.attempt(), EXIT), count(scope.attempt(), RETURN), count(scope.attempt(), Set.of("EXIT_ATTEMPTED")),
                tools, events, safePage, safeSize, total, pages);
    }

    private void insert(Scope scope, long account, String type, String description, String metadata, Instant at) {
        jdbc.update("insert into " + TABLE + "(institution_id,class_id,resource_id,delivery_id,revision_id,attempt_id,account_id,"
                + "event_type,description,metadata,occurred_at) values(?,?,?,?,?,?,?,?,?,?,coalesce(?,clock_timestamp()))",
                scope.institution(), scope.clazz(), scope.evaluation(), scope.delivery(), scope.revision(), scope.attempt(),
                account, type, description, metadata, at == null ? null : Timestamp.from(at));
    }

    private long count(long attempt, Set<String> types) {
        if (types == null) {
            return Objects.requireNonNull(jdbc.queryForObject("select count(*) from " + TABLE + " where attempt_id=?", Long.class, attempt));
        }
        return Objects.requireNonNull(jdbc.queryForObject("select count(*) from " + TABLE + " where attempt_id=? and event_type=any(?)",
                Long.class, attempt, types.toArray(String[]::new)));
    }

    private boolean trackTabExit(SessionPrincipal actor, Scope scope) {
        try {
            Object delivery = read(actor, scope, null, "delivery");
            return delivery instanceof InstitutionalEvaluationRead.Delivery content && content.trackTabExit();
        } catch (ResponseStatusException ex) {
            return false;
        }
    }

    private Object read(SessionPrincipal actor, Scope scope, Long attempt, String projection) {
        return execution.read(actor, scope.institution(), scope.clazz(), scope.evaluation(), scope.delivery(),
                scope.revision(), attempt, projection, null);
    }

    /** Clave del candado del intento, separada de otros candados consultivos por un prefijo fijo. */
    private static long lockKey(long attempt) {
        return 0x7472616365000000L ^ attempt;
    }

    private static Object[] append(Object[] values, Object... more) {
        Object[] all = Arrays.copyOf(values, values.length + more.length);
        System.arraycopy(more, 0, all, values.length, more.length);
        return all;
    }

    private static String trim(String value) {
        if (value == null || value.isBlank()) return null;
        String text = value.trim();
        return text.length() > 200 ? text.substring(0, 200) : text;
    }

    /** Solo la herramienta y un origen corto saneado (letras, dígitos y guion bajo). */
    private static String metadata(AttemptTool tool, String source) {
        List<String> parts = new ArrayList<>();
        if (tool != null) parts.add("tool=" + tool.name());
        if (source != null) {
            String safe = source.replaceAll("[^A-Za-z0-9_]", "");
            if (!safe.isEmpty()) parts.add("source=" + (safe.length() > 40 ? safe.substring(0, 40) : safe));
        }
        return parts.isEmpty() ? null : String.join(";", parts);
    }
}
