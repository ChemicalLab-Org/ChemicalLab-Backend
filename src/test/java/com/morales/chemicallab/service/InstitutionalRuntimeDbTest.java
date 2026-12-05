package com.morales.chemicallab.service;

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
 * docentes de la sección y alumnos con matrícula vigente en ella.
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
        for (String contract : new String[] {"evaluation-v1", "content-v1", "closures-v1"})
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
        long membership = sql.queryForObject("""
            insert into evaluation_runtime.memberships(institution_id,account_id,valid_from) values(?,?,now()-interval '30 days')
            returning id""", Long.class, SCHOOL, account);
        sql.update("insert into evaluation_runtime.roles(membership_id,institution_id,role,valid_from) values(?,?,?,now()-interval '30 days')",
            membership, SCHOOL, role);
        return membership;
    }

    private long student(Fixture f) {
        long account = ++nextAccount;
        sql.update("insert into user_accounts values(?, ?, true)", account, "alumno" + account);
        long membership = member(account, "ESTUDIANTE");
        long enrollment = sql.queryForObject("""
            insert into evaluation_runtime.enrollments(institution_id,class_id,membership_id,account_id,valid_from,valid_until)
            values(?,?,?,?,now()-interval '30 days',now()+interval '300 days') returning id""",
            Long.class, SCHOOL, CLASS, membership, account);
        sql.update("""
            insert into evaluation_runtime.recipients(delivery_id,resource_id,revision_id,institution_id,class_id,enrollment_id,account_id)
            values(?,?,?,?,?,?,?)""", f.delivery, f.resource, f.revision, SCHOOL, CLASS, enrollment, account);
        return account;
    }

    private long attempt(Fixture f, long account, int number, String status, boolean closed, String deadline) {
        var recipient = sql.queryForMap("select id,enrollment_id from evaluation_runtime.recipients where delivery_id=? and account_id=?",
            f.delivery, account);
        return sql.queryForObject("""
            insert into evaluation_runtime.attempts(resource_id,evaluation_id,institution_id,class_id,delivery_id,revision_id,
              recipient_id,account_id,enrollment_id,root_version,attempt_number,payload_checksum,configuration,question_order,
              started_at,deadline,status,grade_closed,submitted_at,graded_at,grade_closed_at)
            values(?,?,?,?,?,?,?,?,?,1,?,md5('x'),'{}'::jsonb,'[]'::jsonb,now()-interval '30 minutes',%s,?,?,
              case when ?='IN_PROGRESS' then null else now()-interval '15 minutes' end,
              case when ?='GRADED' then now()-interval '15 minutes' end, case when ? then now()-interval '15 minutes' end)
            returning id""".formatted(deadline), Long.class, f.resource, f.resource, SCHOOL, CLASS, f.delivery, f.revision,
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
