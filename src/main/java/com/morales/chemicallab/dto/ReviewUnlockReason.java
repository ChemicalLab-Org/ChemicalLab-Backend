package com.morales.chemicallab.dto;

/**
 * Motivo por el que la revisión detallada de una evaluación está (o no) disponible para
 * las estudiantes. La revisión se bloquea mientras el grupo no haya cerrado, para que
 * una alumna que termina antes no pueda ver las respuestas correctas y filtrarlas.
 *
 * <ul>
 *   <li>{@link #DEADLINE_REACHED}: la revisión está disponible porque ya venció el plazo
 *       de la evaluación (fecha límite de la asignación).</li>
 *   <li>{@link #ALL_ASSIGNED_STUDENTS_FINISHED}: todas las alumnas asignadas usaron sus
 *       intentos, o hubo cierre administrativo (archivo o desactivación de todas las
 *       asignaciones).</li>
 *   <li>{@link #LOCKED_WAITING_FOR_GROUP}: la revisión sigue bloqueada hasta que termine
 *       el grupo o venza la última fecha límite.</li>
 *   <li>{@link #NO_DEADLINE}: la revisión sigue bloqueada y alguna asignación no tiene
 *       fecha límite; se abre cuando termine el grupo o con un cierre administrativo.</li>
 * </ul>
 */
public enum ReviewUnlockReason {
    DEADLINE_REACHED,
    ALL_ASSIGNED_STUDENTS_FINISHED,
    LOCKED_WAITING_FOR_GROUP,
    NO_DEADLINE
}
