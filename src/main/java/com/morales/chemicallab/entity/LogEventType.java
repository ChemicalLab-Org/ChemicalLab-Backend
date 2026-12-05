package com.morales.chemicallab.entity;

/**
 * Tipo de evento de trazabilidad registrado por la plataforma. Cada tipo conoce la
 * categoría a la que pertenece por defecto, de modo que al registrar un evento no sea
 * necesario indicar ambos valores por separado.
 *
 * <p>No todos los tipos se utilizan todavía; se deja la estructura preparada para
 * crecer sin tener que modificar el modelo de datos.</p>
 */
public enum LogEventType {

    // Autenticación
    LOGIN_SUCCESS(LogCategory.AUTH),
    LOGIN_FAILED(LogCategory.AUTH),
    LOGOUT(LogCategory.AUTH),
    PASSWORD_CHANGED(LogCategory.AUTH),
    SESSION_REVOKED(LogCategory.AUTH),
    SESSIONS_REVOKED(LogCategory.AUTH),
    PERMISSIONS_CHANGED(LogCategory.USER_MANAGEMENT),
    REST_DENIED(LogCategory.AUTH),
    STOMP_DENIED(LogCategory.AUTH),
    OPERATION_FAILED(LogCategory.SYSTEM),

    // Gestión de usuarios
    USER_CREATED(LogCategory.USER_MANAGEMENT),
    USER_UPDATED(LogCategory.USER_MANAGEMENT),
    USER_DEACTIVATED(LogCategory.USER_MANAGEMENT),
    USER_REACTIVATED(LogCategory.USER_MANAGEMENT),
    PASSWORD_RESET(LogCategory.USER_MANAGEMENT),

    // T11-B1 internal maintenance; no institutional REST/STOMP authorities yet.
    INSTITUTION_CREATED(LogCategory.ADMIN),
    INSTITUTION_STATE_CHANGED(LogCategory.ADMIN),
    MEMBERSHIP_CREATED(LogCategory.USER_MANAGEMENT),
    MEMBERSHIP_STATE_CHANGED(LogCategory.USER_MANAGEMENT),
    MEMBERSHIP_ROLE_GRANTED(LogCategory.USER_MANAGEMENT),
    MEMBERSHIP_ROLE_REVOKED(LogCategory.USER_MANAGEMENT),

    // T11-B2 internal academic maintenance.
    ACADEMIC_PERIOD_CREATED(LogCategory.ADMIN),
    ACADEMIC_PERIOD_STATE_CHANGED(LogCategory.ADMIN),
    ACADEMIC_CLASS_CREATED(LogCategory.ADMIN),
    ACADEMIC_CLASS_STATE_CHANGED(LogCategory.ADMIN),
    TEACHING_ASSIGNMENT_CREATED(LogCategory.USER_MANAGEMENT),
    TEACHING_ASSIGNMENT_STATE_CHANGED(LogCategory.USER_MANAGEMENT),
    ENROLLMENT_CREATED(LogCategory.USER_MANAGEMENT),
    ENROLLMENT_STATE_CHANGED(LogCategory.USER_MANAGEMENT),

    // T11-B3 fictitious internal reconciliation.
    RESOURCE_RECONCILIATION_PROPOSED(LogCategory.ADMIN),
    RESOURCE_RECONCILIATION_APPROVED(LogCategory.ADMIN),
    RESOURCE_RECONCILIATION_APPLIED(LogCategory.ADMIN),
    RESOURCE_RECONCILIATION_CONFLICT(LogCategory.ADMIN),
    RESOURCE_RECONCILIATION_STALE(LogCategory.ADMIN),
    RESOURCE_REVISION_COPIED(LogCategory.ADMIN),

    // Contenidos conceptuales
    CONCEPT_CREATED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_UPDATED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_PUBLISHED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_ARCHIVED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_ASSIGNED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_MATERIAL_ADDED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_MATERIAL_REPLACED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_MATERIAL_REMOVED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_LINK_ADDED(LogCategory.CONCEPT_CONTENT),
    CONCEPT_LINK_REMOVED(LogCategory.CONCEPT_CONTENT),

    // Evaluaciones
    EVALUATION_CREATED(LogCategory.EVALUATION),
    EVALUATION_UPDATED(LogCategory.EVALUATION),
    EVALUATION_CONFIG_UPDATED(LogCategory.EVALUATION),
    EVALUATION_PUBLISHED(LogCategory.EVALUATION),
    EVALUATION_ARCHIVED(LogCategory.EVALUATION),
    EVALUATION_ASSIGNED(LogCategory.EVALUATION),
    // El docente creó o editó una pregunta abierta (revisión manual).
    EVALUATION_OPEN_QUESTION_SAVED(LogCategory.EVALUATION),
    EVALUATION_ATTEMPT_STARTED(LogCategory.EVALUATION),
    EVALUATION_ATTEMPT_SUBMITTED(LogCategory.EVALUATION),
    // El intento quedó pendiente de revisión manual por contener preguntas abiertas.
    EVALUATION_ATTEMPT_PENDING_REVIEW(LogCategory.EVALUATION),
    // El docente revisó/calificó manualmente una respuesta abierta.
    EVALUATION_ANSWER_REVIEWED(LogCategory.EVALUATION),
    // Se completó la revisión manual de un intento y se recalculó la nota final.
    EVALUATION_REVIEW_COMPLETED(LogCategory.EVALUATION),
    // El docente agregó un ajuste manual de puntaje (bonificación o penalización) al intento.
    EVALUATION_ADJUSTMENT_ADDED(LogCategory.EVALUATION),
    // El docente anuló un ajuste manual de puntaje previamente aplicado.
    EVALUATION_ADJUSTMENT_REMOVED(LogCategory.EVALUATION),
    // El docente agregó o actualizó la retroalimentación general de un intento.
    EVALUATION_FEEDBACK_UPDATED(LogCategory.EVALUATION),
    // El docente cerró la calificación de un intento (nota final visible para el estudiante).
    EVALUATION_GRADE_CLOSED(LogCategory.EVALUATION),
    // Incidencia registrada en la trazabilidad de un intento institucional (foco, intento de salida o herramienta).
    EVALUATION_ATTEMPT_EVENT_RECORDED(LogCategory.EVALUATION),

    // Resultados
    RESULT_VIEWED(LogCategory.RESULTS),

    // Pizarra interactiva en vivo
    WHITEBOARD_SESSION_CREATED(LogCategory.WHITEBOARD),
    WHITEBOARD_SESSION_JOINED(LogCategory.WHITEBOARD),
    WHITEBOARD_DRAW_COMMITTED(LogCategory.WHITEBOARD),
    WHITEBOARD_SESSION_PAUSED(LogCategory.WHITEBOARD),
    WHITEBOARD_SESSION_RESUMED(LogCategory.WHITEBOARD),
    WHITEBOARD_SESSION_CLOSED(LogCategory.WHITEBOARD),
    WHITEBOARD_INTERACTION_UPDATED(LogCategory.WHITEBOARD),
    WHITEBOARD_PARTICIPANT_INTERACTION_UPDATED(LogCategory.WHITEBOARD),

    // Sistema / administración
    TECHNICAL_RETENTION_EXECUTED(LogCategory.ADMIN),
    SYSTEM_HEALTH_CHECK(LogCategory.SYSTEM),
    ADMIN_ACTION(LogCategory.ADMIN);

    private final LogCategory defaultCategory;

    LogEventType(LogCategory defaultCategory) {
        this.defaultCategory = defaultCategory;
    }

    public LogCategory getDefaultCategory() {
        return defaultCategory;
    }
}
