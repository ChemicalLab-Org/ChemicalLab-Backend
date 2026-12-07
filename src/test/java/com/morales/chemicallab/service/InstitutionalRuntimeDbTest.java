package com.morales.chemicallab.service;

import com.morales.chemicallab.dto.InstitutionalAttemptTrace;
import com.morales.chemicallab.dto.InstitutionalEvaluationRead;
import com.morales.chemicallab.dto.NewEvaluationExecution;
import com.morales.chemicallab.dto.RegisterAttemptEventRequest;
import com.morales.chemicallab.entity.AttemptEventType;
import com.morales.chemicallab.entity.AttemptTool;
import com.morales.chemicallab.security.SessionPrincipal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static com.morales.chemicallab.service.EvaluationDeliveryAccessService.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Runtime institucional nativo sobre una base desechable propia con los contratos reales evaluation-v1, content-v1
 * y closures-v1. Archivar o retirar: sin intentos nuevos, el intento en curso conserva su plazo (T05) y, sin intentos
 * pendientes, el grupo queda cerrado para la revisión del alumno (18.6). Canal de pizarras de la sección: solo
 * docentes de la sección y alumnos con matrícula vigente en ella. Trazabilidad del intento (traces-v1): solo el intento
 * propio y abierto, sin duplicados, con tope y auditada; la tabla conserva la historia y no admite otro alcance.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InstitutionalRuntimeDbTest {
    private static final long SCHOOL = 1, CLASS = 1, TEACHER = 10;
    private String url, user, password, database;
    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private final EvaluationRuntime runtime = mock(EvaluationRuntime.class);
    private EvaluationRuntimeExecution execution;
    private EvaluationRuntimeCatalog catalog;
    private long nextAccount = 100;

    @BeforeAll
    void install() throws Exception {
        url = System.getProperty("spring.datasource.url", "");
        if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/chemicallab_t01_test"))
            throw new IllegalStateException("Requires the disposable loopback PostgreSQL of the DB tests.");
        user = System.getProperty("spring.datasource.username");
        password = System.getProperty("spring.datasource.password");
        database = "chemicallab_rt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection admin = DriverManager.getConnection(url, user, password)) {
            admin.createStatement().execute("create database " + database);
        }
        source = new SingleConnectionDataSource(url.replace("chemicallab_t01_test", database), user, password, true);
        sql = new JdbcTemplate(source);
        sql.execute("""
            create table user_accounts(id bigint primary key, username varchar(80) not null, active boolean not null default true);
            create table system_logs(id bigint primary key);
            create table evaluations(id bigint); create table evaluation_assignments(id bigint); create table evaluation_attempts(id bigint);
            create table evaluation_questions(id bigint); create table evaluation_options(id bigint); create table evaluation_answers(id bigint);
            create table concept_contents(id bigint); create table concept_assignments(id bigint); create table concept_materials(id bigint);
            create table concept_content_formation_steps(id bigint); create table concept_content_key_points(id bigint);
            create table concept_content_examples(id bigint);
            """);
        for (String contract : new String[] {"evaluation-v1", "content-v1", "closures-v1", "traces-v1"})
            sql.execute(new ClassPathResource("db/runtime/" + contract + ".sql").getContentAsString(StandardCharsets.UTF_8));
        // Los hechos se insertan directamente: los disparadores de autoría y auditoría no son el objeto de esta prueba.
        sql.execute("set session_replication_role = replica");
        sql.update("insert into user_accounts values(?, 'docente', true)", TEACHER);
        sql.update("insert into evaluation_runtime.institutions(id,name) overriding system value values(?, 'Colegio')", SCHOOL);
        sql.update("""
            insert into evaluation_runtime.periods(id,institution_id,name,valid_from,valid_until) overriding system value
            values(1,?,'2026',now()-interval '30 days',now()+interval '300 days')""", SCHOOL);
        sql.update("""
            insert into evaluation_runtime.classes(id,institution_id,period_id,code,name) overriding system value
            values(?,?,1,'A1','Química · 2.º A')""", CLASS, SCHOOL);
        member(TEACHER, "DOCENTE");

        when(runtime.closures()).thenReturn(true);
        when(runtime.closed(anyString(), any())).thenCallRealMethod();
        when(runtime.unit(any(), any(), any(), anyBoolean(), any(), any()))
            .thenAnswer(call -> call.<Supplier<Object>>getArgument(5).get());
        when(runtime.rights(any(), anyLong(), anyLong()))
            .thenAnswer(call -> new EvaluationRuntime.Rights(1, true, false, false, false));
        execution = new EvaluationRuntimeExecution(runtime, sql);
        catalog = new EvaluationRuntimeCatalog(sql, runtime);
    }

    @AfterAll
    void drop() throws Exception {
        if (source != null) source.destroy();
        if (database == null) return;
        try (Connection admin = DriverManager.getConnection(url, user, password)) {
            admin.createStatement().execute("drop database if exists " + database + " with (force)");
        }
    }

    @Test
    void archivingAfterOneOfTwoAttemptsClosesStartsAndReleasesTheReviewWhenNobodyIsAnswering() {
        var f = evaluation(2);
        long pupil = student(f);
        long first = attempt(f, pupil, 1, "GRADED", true, "now()-interval '10 minutes'");

        // Abierta: puede iniciar el 2.º intento y la revisión espera a la fecha límite del grupo.
        assertThat(delivery(pupil)).isEqualTo(new InstitutionalEvaluationCatalog.Delivery(f.delivery, f.resource, f.revision,
            "Óxidos", deliveryRow(f).startsAt(), deliveryRow(f).dueAt(), true, 1, false, false));
        assertThat(resolve(f, Action.START_OWN_ATTEMPT, pupil, null)).isEqualTo(Projection.DELIVERY_WITHOUT_CORRECTION);
        denied(f, Action.READ_CORRECTION, pupil, first);

        archive(f);
        var closed = delivery(pupil);
        assertThat(closed.withdrawn()).isTrue();
        assertThat(closed.remainingAttempts()).isEqualTo(1);
        denied(f, Action.START_OWN_ATTEMPT, pupil, null);
        denied(f, Action.READ_DELIVERY, pupil, null);
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, first)).isEqualTo(Projection.OWN_CORRECTION);
    }

    @Test
    void anAttemptInProgressKeepsItsDeadlineAndKeepsTheReviewLockedUntilItEndsOrExpires() {
        var f = evaluation(2);
        long pupil = student(f), peer = student(f);
        long finished = attempt(f, pupil, 1, "GRADED", true, "now()-interval '10 minutes'");
        long running = attempt(f, peer, 1, "IN_PROGRESS", false, "now()+interval '20 minutes'");

        archive(f);
        // T05: quien ya estaba respondiendo sigue leyendo la entrega y guardando hasta su plazo.
        assertThat(resolve(f, Action.READ_DELIVERY, peer, null)).isEqualTo(Projection.DELIVERY_WITHOUT_CORRECTION);
        assertThat(resolve(f, Action.SAVE_OWN_ANSWER, peer, running)).isEqualTo(Projection.OWN_ATTEMPT_WITHOUT_CORRECTION);
        denied(f, Action.START_OWN_ATTEMPT, pupil, null);
        denied(f, Action.READ_CORRECTION, pupil, finished);

        // Vencido su plazo, el intento en curso ya no puede cambiar: cuenta como terminado para el grupo.
        sql.update("update evaluation_runtime.attempts set started_at=now()-interval '40 minutes',"
            + " deadline=now()-interval '1 minute' where id=?", running);
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, finished)).isEqualTo(Projection.OWN_CORRECTION);

        // Entregado con una pregunta abierta pendiente: se mantiene la regla de calificación del docente.
        sql.update("update evaluation_runtime.attempts set status='PENDING_MANUAL_REVIEW', submitted_at=now() where id=?", running);
        denied(f, Action.READ_CORRECTION, pupil, finished);
        sql.update("update evaluation_runtime.attempts set status='GRADED', graded_at=now(), grade_closed=true, grade_closed_at=now() where id=?", running);
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, finished)).isEqualTo(Projection.OWN_CORRECTION);
    }

    @Test
    void withdrawingOneSectionKeepsTheReviewLockedWhileAnotherDeliveryIsStillOpen() {
        var f = evaluation(2);
        long pupil = student(f);
        long finished = attempt(f, pupil, 1, "GRADED", true, "now()-interval '10 minutes'");
        sql.update("""
            insert into evaluation_runtime.classes(id,institution_id,period_id,code,name) overriding system value
            values(?,?,1,?,'Química · 2.º B') on conflict do nothing""", CLASS + 1, SCHOOL, "B" + f.resource);
        sql.update("""
            insert into evaluation_runtime.deliveries(resource_id,revision_id,institution_id,class_id,starts_at,due_at)
            values(?,?,?,?,now()-interval '1 day',now()+interval '30 days')""", f.resource, f.revision, SCHOOL, CLASS + 1);

        withdraw(f);
        assertThat(delivery(pupil).withdrawn()).isTrue();
        denied(f, Action.START_OWN_ATTEMPT, pupil, null);
        denied(f, Action.READ_CORRECTION, pupil, finished);
    }

    @Test
    void theOnlyStudentWithHerOnlyAttemptOpensTheReviewBeforeTheDeadline() {
        var f = evaluation(1);
        long pupil = student(f);
        long finished = attempt(f, pupil, 1, "GRADED", true, "now()+interval '10 minutes'");
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, finished)).isEqualTo(Projection.OWN_CORRECTION);
        assertThat(catalog.attempts(actor(pupil), SCHOOL, CLASS, f.delivery, false, 0, 25).items())
            .singleElement().satisfies(row -> assertThat(row.gradeClosed()).isTrue());
    }

    @Test
    void aPendingClassmateKeepsTheReviewLockedUntilSheSubmitsOrTheDeadlinePasses() {
        var f = evaluation(1);
        long pupil = student(f), peer = student(f);
        long finished = attempt(f, pupil, 1, "GRADED", true, "now()+interval '10 minutes'");
        denied(f, Action.READ_CORRECTION, pupil, finished);

        // Un intento abierto, aun con su tiempo agotado, no cuenta como terminado antes de la fecha límite.
        long running = attempt(f, peer, 1, "IN_PROGRESS", false, "now()+interval '10 minutes'");
        denied(f, Action.READ_CORRECTION, pupil, finished);
        sql.update("update evaluation_runtime.attempts set deadline=now()-interval '1 minute' where id=?", running);
        denied(f, Action.READ_CORRECTION, pupil, finished);
        sql.update("update evaluation_runtime.attempts set status='GRADED', submitted_at=now(), graded_at=now(),"
            + " grade_closed=true, grade_closed_at=now() where id=?", running);
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, finished)).isEqualTo(Projection.OWN_CORRECTION);

        // La regla por fecha se conserva: vencida la ventana, se abre aunque falte una alumna.
        var due = evaluation(1);
        long early = student(due);
        student(due);
        long sent = attempt(due, early, 1, "GRADED", true, "now()-interval '10 minutes'");
        denied(due, Action.READ_CORRECTION, early, sent);
        sql.update("update evaluation_runtime.deliveries set due_at=now()-interval '1 minute' where id=?", due.delivery);
        assertThat(resolve(due, Action.READ_CORRECTION, early, sent)).isEqualTo(Projection.OWN_CORRECTION);
    }

    @Test
    void everyAttemptMustBeUsedBeforeTheGroupCounts() {
        var f = evaluation(2);
        long pupil = student(f);
        long first = attempt(f, pupil, 1, "GRADED", true, "now()+interval '10 minutes'");
        denied(f, Action.READ_CORRECTION, pupil, first);
        attempt(f, pupil, 2, "GRADED", true, "now()+interval '10 minutes'");
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, first)).isEqualTo(Projection.OWN_CORRECTION);
    }

    @Test
    void everySectionMustHaveStartedHaveStudentsAndBeFinished() {
        var f = evaluation(1);
        long pupil = student(f);
        long finished = attempt(f, pupil, 1, "GRADED", true, "now()+interval '10 minutes'");
        long other = clazz(SCHOOL, 1);
        var b = new Fixture(f.resource, f.revision, sql.queryForObject("""
            insert into evaluation_runtime.deliveries(resource_id,revision_id,institution_id,class_id,starts_at,due_at)
            values(?,?,?,?,now()-interval '1 day',now()+interval '30 days') returning id""",
            Long.class, f.resource, f.revision, SCHOOL, other));
        denied(f, Action.READ_CORRECTION, pupil, finished); // sección asignada sin alumnas

        long peer = student(b, SCHOOL, other);
        denied(f, Action.READ_CORRECTION, pupil, finished);
        attempt(b, SCHOOL, other, peer, 1, "GRADED", true, "now()+interval '10 minutes'");
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, finished)).isEqualTo(Projection.OWN_CORRECTION);

        sql.update("update evaluation_runtime.deliveries set starts_at=now()+interval '1 day' where id=?", b.delivery);
        denied(f, Action.READ_CORRECTION, pupil, finished); // aún no empieza
    }

    @Test
    void anOpenQuestionStillWaitsForTheTeacherToCloseTheGrade() {
        var f = evaluation(1);
        long pupil = student(f);
        long sent = attempt(f, pupil, 1, "PENDING_MANUAL_REVIEW", false, "now()+interval '10 minutes'");
        denied(f, Action.READ_CORRECTION, pupil, sent);
        sql.update("update evaluation_runtime.attempts set status='GRADED', graded_at=now() where id=?", sent);
        denied(f, Action.READ_CORRECTION, pupil, sent);
        sql.update("update evaluation_runtime.attempts set grade_closed=true, grade_closed_at=now() where id=?", sent);
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, sent)).isEqualTo(Projection.OWN_CORRECTION);
    }

    @Test
    void onlyAssignedStudentsWithACurrentEnrollmentInThatSchoolCount() {
        var f = evaluation(1);
        long pupil = student(f), former = student(f);
        long finished = attempt(f, pupil, 1, "GRADED", true, "now()+interval '10 minutes'");
        // Otro colegio con el mismo grado y sección, y su propia evaluación pendiente.
        sql.update("insert into evaluation_runtime.institutions(id,name) overriding system value values(2,'Otro colegio') on conflict do nothing");
        sql.update("""
            insert into evaluation_runtime.periods(id,institution_id,name,valid_from,valid_until) overriding system value
            values(2,2,'2026',now()-interval '30 days',now()+interval '300 days') on conflict do nothing""");
        long foreign = clazz(2, 2);
        sql.update("update evaluation_runtime.classes set name=(select name from evaluation_runtime.classes where id=?) where id=?", CLASS, foreign);
        enroll(++nextAccount, 2, foreign);
        denied(f, Action.READ_CORRECTION, pupil, finished); // por la compañera, no por el otro colegio

        sql.update("update evaluation_runtime.enrollments set ended_at=now() where account_id=?", former);
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, finished)).isEqualTo(Projection.OWN_CORRECTION);

        // Matriculada después de asignar: no es destinataria, no puede rendirla y no vuelve a bloquear.
        enroll(++nextAccount, SCHOOL, CLASS);
        assertThat(resolve(f, Action.READ_CORRECTION, pupil, finished)).isEqualTo(Projection.OWN_CORRECTION);
        // Una destinataria que recupera el acceso sí vuelve a bloquear.
        sql.update("update evaluation_runtime.enrollments set ended_at=null where account_id=?", former);
        denied(f, Action.READ_CORRECTION, pupil, finished);
    }

    @Test
    void revisionsTellWhetherEachEvaluationBelongsToTheRequestedSection() {
        var f = evaluation(1);
        long other = CLASS + 1;
        sql.update("""
            insert into evaluation_runtime.classes(id,institution_id,period_id,code,name) overriding system value
            values(?,?,1,'B1','Química · 2.º B') on conflict do nothing""", other, SCHOOL);
        long membership = sql.queryForObject("select id from evaluation_runtime.memberships where account_id=?", Long.class, TEACHER);
        when(runtime.rights(any(), anyLong(), anyLong())).thenReturn(new EvaluationRuntime.Rights(membership, false, true, true, false));
        try {
            assertThat(catalog.revisions(actor(TEACHER), SCHOOL, CLASS, 0, 25).items())
                .filteredOn(row -> row.evaluationId() == f.resource).singleElement()
                .satisfies(row -> assertThat(row.inClass()).isTrue());
            assertThat(catalog.revisions(actor(TEACHER), SCHOOL, other, 0, 25).items())
                .filteredOn(row -> row.evaluationId() == f.resource).singleElement()
                .satisfies(row -> assertThat(row.inClass()).isFalse());
            sql.update("""
                insert into evaluation_runtime.deliveries(resource_id,revision_id,institution_id,class_id,starts_at,due_at)
                values(?,?,?,?,now()-interval '1 day',now()+interval '30 days') on conflict do nothing""", f.resource, f.revision, SCHOOL, other);
            assertThat(catalog.revisions(actor(TEACHER), SCHOOL, other, 0, 25).items())
                .filteredOn(row -> row.evaluationId() == f.resource).singleElement()
                .satisfies(row -> assertThat(row.inClass()).isTrue());
        } finally {
            when(runtime.rights(any(), anyLong(), anyLong())).thenReturn(new EvaluationRuntime.Rights(1, true, false, false, false));
        }
    }

    @Test
    void theSectionWhiteboardChannelAdmitsOnlyItsTeachersAndCurrentlyEnrolledStudents() {
        var access = new InstitutionalWhiteboardAccess(sql, runtime, mock(WhiteboardRuntimeContract.class));
        var f = evaluation(1);
        long pupil = student(f);
        long other = CLASS + 1;
        sql.update("""
            insert into evaluation_runtime.classes(id,institution_id,period_id,code,name) overriding system value
            values(?,?,1,'B1','Química · 2.º B') on conflict do nothing""", other, SCHOOL);
        sql.update("insert into evaluation_runtime.institutions(id,name) overriding system value values(2,'Otro colegio') on conflict do nothing");
        sql.update("""
            insert into evaluation_runtime.periods(id,institution_id,name,valid_from,valid_until) overriding system value
            values(2,2,'2026',now()-interval '30 days',now()+interval '300 days') on conflict do nothing""");
        sql.update("""
            insert into evaluation_runtime.classes(id,institution_id,period_id,code,name) overriding system value
            values(3,2,2,'A1','Química · 2.º A') on conflict do nothing""");

        access.observe(actor(pupil), section(SCHOOL, CLASS, false), true);
        for (var denied : java.util.List.of(section(SCHOOL, other, false), section(2, 3, false), section(SCHOOL, CLASS, true))) {
            assertThatThrownBy(() -> access.observe(actor(pupil), denied, true))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        }
        // La matrícula terminada retira el acceso al canal.
        sql.update("update evaluation_runtime.enrollments set ended_at=now() where account_id=?", pupil);
        assertThatThrownBy(() -> access.observe(actor(pupil), section(SCHOOL, CLASS, false), true))
            .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

        // El docente necesita enseñar en esa sección.
        assertThatThrownBy(() -> access.observe(actor(TEACHER), section(SCHOOL, CLASS, true), true))
            .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        long membership = sql.queryForObject("select id from evaluation_runtime.memberships where account_id=?", Long.class, TEACHER);
        sql.update("""
            insert into evaluation_runtime.teaching(institution_id,class_id,membership_id,faculty,valid_from,valid_until)
            values(?,?,?,'RESPONSABLE',now()-interval '30 days',now()+interval '300 days')""", SCHOOL, CLASS, membership);
        access.observe(actor(TEACHER), section(SCHOOL, CLASS, true), true);
        assertThatThrownBy(() -> access.observe(actor(TEACHER), section(SCHOOL, other, true), true))
            .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    }

    @Test
    void attemptIncidentsAreAcceptedOnlyOnTheOpenAttemptDeduplicatedCappedAndAudited() {
        var f = evaluation(1);
        long pupil = student(f);
        long running = attempt(f, pupil, 1, "IN_PROGRESS", false, "now()+interval '20 minutes'");
        var reader = mock(NewEvaluationExecutionService.class);
        var audit = mock(AuditLogService.class);
        var status = new java.util.concurrent.atomic.AtomicReference<>("IN_PROGRESS");
        var deadline = new java.util.concurrent.atomic.AtomicReference<>(Instant.now().plusSeconds(1200));
        var track = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(reader.read(any(), anyLong(), anyLong(), anyLong(), anyLong(), anyLong(), any(), anyString(), any()))
            .thenAnswer(call -> switch (call.<String>getArgument(7)) {
                case "own" -> new NewEvaluationExecution.Attempt(null, running, status.get(), 1, Instant.now().minusSeconds(60),
                    deadline.get(), List.of(), 0, List.of());
                case "delivery" -> new InstitutionalEvaluationRead.Delivery(null, "Óxidos", null, null, null, 30, false, true,
                    track.get(), "ALL_AT_ONCE", false, List.of(), Instant.now());
                default -> new NewEvaluationExecution.Review(null, running, pupil, status.get(), null, null, null, null, false,
                    null, null, Instant.now(), null, List.of(), List.of());
            });
        var events = new InstitutionalAttemptEventService(reader, sql,
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(source), audit);
        var scope = new InstitutionalAttemptEventService.Scope(SCHOOL, CLASS, f.resource, f.delivery, f.revision, running);
        var student = actor(pupil);

        // Los hitos los pone el servidor una sola vez, aunque la operación se reintente.
        events.lifecycle(student, scope, AttemptEventType.ATTEMPT_STARTED, null);
        events.lifecycle(student, scope, AttemptEventType.ATTEMPT_STARTED, null);
        assertThat(status(() -> events.record(student, scope, request(AttemptEventType.ATTEMPT_SUBMITTED, null, null)))).isEqualTo(400);

        var hidden = request(AttemptEventType.TAB_HIDDEN, null, "VISIBILITY_CHANGE");
        assertThat(events.record(student, scope, hidden).recorded()).isTrue();
        assertThat(events.record(student, scope, hidden).recorded()).as("mismo hecho repetido").isFalse();
        var tool = new RegisterAttemptEventRequest(AttemptEventType.TOOL_OPENED, "x".repeat(250), AttemptTool.PERIODIC_TABLE, "BUTTON<x>");
        var summary = events.record(student, scope, tool);
        assertThat(summary.recorded()).isTrue();
        assertThat(summary.totalEvents()).isEqualTo(3);
        assertThat(summary.tabExitCount()).isEqualTo(1);
        verify(audit, times(2)).recordEvent(eq(com.morales.chemicallab.entity.LogEventType.EVALUATION_ATTEMPT_EVENT_RECORDED),
            any(), eq("InstitutionalAttempt"), eq(running), any(), anyString(), anyString(), anyString());

        // Sin detección de pestaña no se aceptan incidencias de foco; el intento de salida sí.
        track.set(false);
        assertThat(status(() -> events.record(student, scope, request(AttemptEventType.WINDOW_BLUR, null, null)))).isEqualTo(400);
        assertThat(events.record(student, scope, request(AttemptEventType.EXIT_ATTEMPTED, null, "BUTTON_EXIT")).recorded()).isTrue();

        // Docente: la línea de tiempo en orden, sin datos del contenido, con la herramienta y el origen saneado.
        var trace = events.trace(actor(TEACHER), scope, 0, 25);
        assertThat(trace.events()).extracting(InstitutionalAttemptTrace.Event::eventType)
            .containsExactly("ATTEMPT_STARTED", "TAB_HIDDEN", "TOOL_OPENED", "EXIT_ATTEMPTED");
        assertThat(trace.events().get(2).metadata()).isEqualTo("tool=PERIODIC_TABLE;source=BUTTONx");
        assertThat(trace.events().get(2).description()).hasSize(200);
        assertThat(trace.toolsUsed()).containsExactly("PERIODIC_TABLE");
        assertThat(trace.trackTabExit()).isTrue();
        assertThat(trace.exitAttemptCount()).isEqualTo(1);

        // Tope por intento: no se registra más, pero la respuesta no falla.
        sql.update("""
            insert into evaluation_runtime.attempt_events(institution_id,class_id,resource_id,delivery_id,revision_id,attempt_id,
              account_id,event_type,occurred_at)
            select ?,?,?,?,?,?,?,'NAVIGATION_BLOCKED',now()-make_interval(secs=>g) from generate_series(1,?) g""",
            SCHOOL, CLASS, f.resource, f.delivery, f.revision, running, pupil,
            InstitutionalAttemptEventService.MAX_EVENTS_PER_ATTEMPT - 4);
        assertThat(events.record(student, scope, request(AttemptEventType.TOOL_RETURNED, AttemptTool.PERIODIC_TABLE, null))
            .recorded()).isFalse();

        // Fuera de la ventana: enviado o vencido su plazo (T05), ya no admite incidencias.
        deadline.set(Instant.now().minusSeconds(1));
        assertThat(status(() -> events.record(student, scope, request(AttemptEventType.EXIT_ATTEMPTED, null, null)))).isEqualTo(409);
        deadline.set(Instant.now().plusSeconds(1200));
        status.set("GRADED");
        assertThat(status(() -> events.record(student, scope, request(AttemptEventType.EXIT_ATTEMPTED, null, null)))).isEqualTo(409);
        verify(audit, times(3)).recordEvent(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void theTraceTableAcceptsOnlyTheAttemptsOwnScopeAndKeepsItsHistory() {
        var f = evaluation(1);
        long pupil = student(f), peer = student(f);
        long running = attempt(f, pupil, 1, "IN_PROGRESS", false, "now()+interval '20 minutes'");
        long done = attempt(f, peer, 1, "GRADED", true, "now()+interval '20 minutes'");
        sql.update("insert into evaluation_runtime.quotas(institution_id,max_rows,max_bytes) values(?,100000,100000000) on conflict do nothing", SCHOOL);
        sql.execute("set session_replication_role = origin");
        try {
            trace(f, running, pupil, "TAB_HIDDEN");
            assertThatThrownBy(() -> trace(f, running, peer, "TAB_HIDDEN")).hasMessageContaining("Attempt trace scope mismatch");
            assertThatThrownBy(() -> trace(f, done, peer, "WINDOW_BLUR")).hasMessageContaining("requires an open attempt");
            trace(f, done, peer, "ATTEMPT_SUBMITTED");
            assertThatThrownBy(() -> trace(f, done, peer, "ATTEMPT_SUBMITTED"))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
            assertThatThrownBy(() -> sql.update("update evaluation_runtime.attempt_events set metadata='x' where attempt_id=?", running))
                .hasMessageContaining("Retain attempt traces");
            assertThatThrownBy(() -> sql.update("delete from evaluation_runtime.attempt_events where attempt_id=?", running))
                .hasMessageContaining("Retain attempt traces");
        } finally {
            sql.execute("set session_replication_role = replica");
        }
    }

    private void trace(Fixture f, long attempt, long account, String type) {
        sql.update("""
            insert into evaluation_runtime.attempt_events(institution_id,class_id,resource_id,delivery_id,revision_id,attempt_id,
              account_id,event_type) values(?,?,?,?,?,?,?,?)""",
            SCHOOL, CLASS, f.resource, f.delivery, f.revision, attempt, account, type);
    }

    private static RegisterAttemptEventRequest request(AttemptEventType type, AttemptTool tool, String source) {
        return new RegisterAttemptEventRequest(type, null, tool, source);
    }

    private static int status(Runnable call) {
        try {
            call.run();
        } catch (ResponseStatusException ex) {
            return ex.getStatusCode().value();
        }
        throw new AssertionError("Se esperaba un rechazo");
    }

    private static com.morales.chemicallab.security.WhiteboardScope.Target section(long school, long clazz, boolean teacher) {
        return new com.morales.chemicallab.security.WhiteboardScope.Target(
            new com.morales.chemicallab.security.WhiteboardScope(school, clazz, teacher), 0);
    }

    private record Fixture(long resource, long revision, long delivery) {}

    private Fixture evaluation(int maxAttempts) {
        long membership = sql.queryForObject("select id from evaluation_runtime.memberships where account_id=?", Long.class, TEACHER);
        long resource = sql.queryForObject("""
            insert into evaluation_runtime.resources(institution_id,origin_class_id,author_account_id,author_membership_id,max_attempts)
            values(?,?,?,?,?) returning id""", Long.class, SCHOOL, CLASS, TEACHER, membership, maxAttempts);
        long revision = sql.queryForObject("""
            insert into evaluation_runtime.revisions(resource_id,institution_id,revision_number,status,payload,published_at)
            values(?,?,1,'PUBLISHED','{"resource":{"title":"Óxidos"}}'::jsonb,now()-interval '2 days') returning id""",
            Long.class, resource, SCHOOL);
        long delivery = sql.queryForObject("""
            insert into evaluation_runtime.deliveries(resource_id,revision_id,institution_id,class_id,starts_at,due_at)
            values(?,?,?,?,now()-interval '1 day',now()+interval '30 days') returning id""",
            Long.class, resource, revision, SCHOOL, CLASS);
        return new Fixture(resource, revision, delivery);
    }

    private long member(long account, String role) {
        return member(account, role, SCHOOL);
    }

    private long member(long account, String role, long school) {
        long membership = sql.queryForObject("""
            insert into evaluation_runtime.memberships(institution_id,account_id,valid_from) values(?,?,now()-interval '30 days')
            returning id""", Long.class, school, account);
        sql.update("insert into evaluation_runtime.roles(membership_id,institution_id,role,valid_from) values(?,?,?,now()-interval '30 days')",
            membership, school, role);
        return membership;
    }

    /** Sección nueva: las otras pruebas reutilizan CLASS + 1 y el id 3. */
    private long clazz(long school, long period) {
        long id = 1000 + ++nextAccount;
        sql.update("""
            insert into evaluation_runtime.classes(id,institution_id,period_id,code,name) overriding system value
            values(?,?,?,?,'Química')""", id, school, period, "X" + id);
        return id;
    }

    private long enroll(long account, long school, long clazz) {
        sql.update("insert into user_accounts values(?, ?, true)", account, "alumno" + account);
        long membership = member(account, "ESTUDIANTE", school);
        return sql.queryForObject("""
            insert into evaluation_runtime.enrollments(institution_id,class_id,membership_id,account_id,valid_from,valid_until)
            values(?,?,?,?,now()-interval '30 days',now()+interval '300 days') returning id""",
            Long.class, school, clazz, membership, account);
    }

    private long student(Fixture f) {
        return student(f, SCHOOL, CLASS);
    }

    private long student(Fixture f, long school, long clazz) {
        long account = ++nextAccount;
        long enrollment = enroll(account, school, clazz);
        sql.update("""
            insert into evaluation_runtime.recipients(delivery_id,resource_id,revision_id,institution_id,class_id,enrollment_id,account_id)
            values(?,?,?,?,?,?,?)""", f.delivery, f.resource, f.revision, school, clazz, enrollment, account);
        return account;
    }

    private long attempt(Fixture f, long account, int number, String status, boolean closed, String deadline) {
        return attempt(f, SCHOOL, CLASS, account, number, status, closed, deadline);
    }

    private long attempt(Fixture f, long school, long clazz, long account, int number, String status, boolean closed, String deadline) {
        var recipient = sql.queryForMap("select id,enrollment_id from evaluation_runtime.recipients where delivery_id=? and account_id=?",
            f.delivery, account);
        return sql.queryForObject("""
            insert into evaluation_runtime.attempts(resource_id,evaluation_id,institution_id,class_id,delivery_id,revision_id,
              recipient_id,account_id,enrollment_id,root_version,attempt_number,payload_checksum,configuration,question_order,
              started_at,deadline,status,grade_closed,submitted_at,graded_at,grade_closed_at)
            values(?,?,?,?,?,?,?,?,?,1,?,md5('x'),'{}'::jsonb,'[]'::jsonb,now()-interval '30 minutes',%s,?,?,
              case when ?='IN_PROGRESS' then null else now()-interval '15 minutes' end,
              case when ?='GRADED' then now()-interval '15 minutes' end, case when ? then now()-interval '15 minutes' end)
            returning id""".formatted(deadline), Long.class, f.resource, f.resource, school, clazz, f.delivery, f.revision,
            recipient.get("id"), account, recipient.get("enrollment_id"), number, status, closed, status, status, closed);
    }

    private void archive(Fixture f) {
        sql.update("insert into evaluation_runtime.closures(kind,resource_id,institution_id,class_id,operation_id) values('ARCHIVE',?,?,?,?)",
            f.resource, SCHOOL, CLASS, UUID.randomUUID());
    }

    private void withdraw(Fixture f) {
        sql.update("""
            insert into evaluation_runtime.closures(kind,resource_id,institution_id,class_id,delivery_id,revision_id,operation_id)
            values('WITHDRAW',?,?,?,?,?,?)""", f.resource, SCHOOL, CLASS, f.delivery, f.revision, UUID.randomUUID());
    }

    private SessionPrincipal actor(long account) {
        SessionPrincipal actor = mock(SessionPrincipal.class);
        when(actor.userId()).thenReturn(account);
        return actor;
    }

    private InstitutionalEvaluationCatalog.Delivery delivery(long account) {
        var page = catalog.deliveries(actor(account), SCHOOL, CLASS, 0, 25);
        assertThat(page.items()).hasSize(1);
        return page.items().get(0);
    }

    private InstitutionalEvaluationCatalog.Delivery deliveryRow(Fixture f) {
        var row = sql.queryForMap("select starts_at,due_at from evaluation_runtime.deliveries where id=?", f.delivery);
        return new InstitutionalEvaluationCatalog.Delivery(f.delivery, f.resource, f.revision, "Óxidos",
            ((java.sql.Timestamp) row.get("starts_at")).toInstant(), ((java.sql.Timestamp) row.get("due_at")).toInstant(),
            true, 0, false);
    }

    private Projection resolve(Fixture f, Action action, long account, Long attempt) {
        return execution.resolve(actor(account), new Request(Contract.NEW, action, SCHOOL, CLASS, f.resource, f.delivery,
            f.revision, account, attempt)).projection();
    }

    private void denied(Fixture f, Action action, long account, Long attempt) {
        assertThatThrownBy(() -> resolve(f, action, account, attempt)).isInstanceOf(ResponseStatusException.class);
    }
}
