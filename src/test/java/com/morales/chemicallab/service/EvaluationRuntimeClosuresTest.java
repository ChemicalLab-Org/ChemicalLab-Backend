package com.morales.chemicallab.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.morales.chemicallab.entity.LogEventType;
import com.morales.chemicallab.entity.SystemLog;
import com.morales.chemicallab.security.SessionPrincipal;
import jakarta.persistence.EntityManager;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EvaluationRuntimeClosuresTest {
    private final EvaluationRuntime runtime = mock(EvaluationRuntime.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AuditLogWriter audit = mock(AuditLogWriter.class);
    private final EntityManager entities = mock(EntityManager.class);
    private final EvaluationRuntimeClosures closures =
        new EvaluationRuntimeClosures(runtime, jdbc, audit, entities, new ObjectMapper());
    private final SessionPrincipal actor = mock(SessionPrincipal.class);

    private static byte[] body(String json) { return json.getBytes(StandardCharsets.UTF_8); }

    private static HttpStatus status(Throwable failure) {
        return HttpStatus.valueOf(((ResponseStatusException) failure).getStatusCode().value());
    }

    @Test
    void rejectsBodiesWithAnythingButOneOperationId() {
        for (String json : List.of("{}", "[]", "{\"operationId\":\"x\"}", "{\"operationId\":7}",
                "{\"operationId\":\"" + UUID.randomUUID() + "\",\"version\":1}", "nope")) {
            assertThatThrownBy(() -> closures.archive(actor, 1, 2, 3, body(json)))
                .satisfies(failure -> assertThat(status(failure)).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        verifyNoInteractions(jdbc, audit);
    }

    @Test
    void reportsNotFoundUntilTheClosureContractIsInstalled() {
        when(runtime.closures()).thenReturn(false);
        assertThatThrownBy(() -> closures.withdraw(actor, 1, 2, 3, 4, 5, body("{\"operationId\":\"" + UUID.randomUUID() + "\"}")))
            .satisfies(failure -> assertThat(status(failure)).isEqualTo(HttpStatus.NOT_FOUND));
        verify(runtime, never()).unit(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deniesWithoutAuditWhenTheDeliveryIsNotInTheRequestedSection() {
        when(runtime.closures()).thenReturn(true);
        when(runtime.unit(eq(actor), eq(1L), eq(3L), eq(true), any(), any()))
            .thenAnswer(call -> call.<Supplier<Object>>getArgument(5).get());
        when(runtime.rights(actor, 1, 2)).thenReturn(new EvaluationRuntime.Rights(9, false, true, true, false));
        when(actor.userId()).thenReturn(11L);
        // The delivery belongs to another class or school: the scoped lookup returns no row.
        when(jdbc.queryForList(contains("from evaluation_runtime.deliveries d"), eq(Boolean.class), any(Object[].class)))
            .thenReturn(List.of());
        assertThatThrownBy(() -> closures.withdraw(actor, 1, 2, 3, 4, 5, body("{\"operationId\":\"" + UUID.randomUUID() + "\"}")))
            .satisfies(failure -> assertThat(status(failure)).isEqualTo(HttpStatus.FORBIDDEN));
        verify(runtime, never()).begin(any(), anyLong(), anyLong(), any(), any(), any(), any());
        verifyNoInteractions(audit);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deniesArchivingToATeacherWithoutTheSection() {
        when(runtime.closures()).thenReturn(true);
        when(runtime.unit(eq(actor), eq(1L), eq(3L), eq(true), any(), any()))
            .thenAnswer(call -> call.<Supplier<Object>>getArgument(5).get());
        when(runtime.rights(actor, 1, 2)).thenReturn(new EvaluationRuntime.Rights(9, false, false, true, false));
        assertThatThrownBy(() -> closures.archive(actor, 1, 2, 3, body("{\"operationId\":\"" + UUID.randomUUID() + "\"}")))
            .satisfies(failure -> assertThat(status(failure)).isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(audit);
    }

    @Test
    @SuppressWarnings("unchecked")
    void archivesWithReceiptAndAuditInTheSameUnit() {
        UUID key = UUID.randomUUID();
        Instant closedAt = Instant.parse("2026-12-04T15:00:00Z");
        when(runtime.closures()).thenReturn(true);
        when(runtime.unit(eq(actor), eq(1L), eq(3L), eq(true), eq(key), any()))
            .thenAnswer(call -> call.<Supplier<Object>>getArgument(5).get());
        when(runtime.rights(actor, 1, 2)).thenReturn(new EvaluationRuntime.Rights(9, false, true, true, false));
        when(actor.userId()).thenReturn(11L);
        when(runtime.encode(any())).thenReturn("request");
        when(jdbc.queryForList(contains("from evaluation_runtime.resources s"), eq(Boolean.class), any(Object[].class)))
            .thenReturn(List.of(true));
        when(jdbc.queryForObject(contains("select exists"), eq(Boolean.class), any(Object[].class))).thenReturn(false);
        when(jdbc.queryForObject(contains("insert into evaluation_runtime.closures"), eq(Timestamp.class), any(Object[].class)))
            .thenReturn(Timestamp.from(closedAt));
        doAnswer(call -> { call.<SystemLog>getArgument(0).setId(77L); return null; }).when(audit).persist(any());

        var receipt = closures.archive(actor, 1, 2, 3, body("{\"operationId\":\"" + key + "\"}"));

        assertThat(receipt).isEqualTo(new EvaluationRuntimeClosures.Receipt(key, "ARCHIVE", 3, null, closedAt));
        var event = ArgumentCaptor.forClass(SystemLog.class);
        verify(audit).persist(event.capture());
        assertThat(event.getValue().getEventType()).isEqualTo(LogEventType.EVALUATION_ARCHIVED);
        assertThat(event.getValue().getCorrelationId()).isEqualTo(key);
        assertThat(event.getValue().getActorUserId()).isEqualTo(11L);
        var order = inOrder(runtime, audit, entities);
        order.verify(runtime).begin(actor, 1, 2, 3L, key, EvaluationRuntimeClosures.ARCHIVE, "request");
        order.verify(audit).persist(any());
        order.verify(entities).flush();
        order.verify(runtime).finish(key, 3L, receipt, 77L);
    }
}
