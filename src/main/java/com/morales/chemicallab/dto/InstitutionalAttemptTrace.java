package com.morales.chemicallab.dto;

import java.time.Instant;
import java.util.List;

/** Trazabilidad de un intento institucional para el docente: nunca respuestas, claves ni contenido de preguntas. */
public final class InstitutionalAttemptTrace {
    private InstitutionalAttemptTrace() {}

    public record Event(long id, String eventType, String description, String metadata, Instant occurredAt) {}

    public record Trace(long attemptId, String status, Instant startedAt, Instant submittedAt, Long timeUsedSeconds,
                        boolean trackTabExit, long totalEvents, long tabExitCount, long tabReturnCount,
                        long exitAttemptCount, List<String> toolsUsed, List<Event> events,
                        int page, int size, long totalElements, int totalPages) {}
}
