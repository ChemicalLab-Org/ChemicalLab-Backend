package com.morales.chemicallab.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.morales.chemicallab.dto.NewEvaluationExecution.Answer;
import com.morales.chemicallab.dto.NewEvaluationExecution.Attempt;
import com.morales.chemicallab.dto.NewEvaluationExecution.Receipt;
import com.morales.chemicallab.entity.Role;
import com.morales.chemicallab.entity.SystemLog;
import com.morales.chemicallab.security.AccountSessionService;
import com.morales.chemicallab.security.SessionPrincipal;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Responder antes de avanzar o enviar, con el contrato y los disparadores que usa producción (evaluation-v1) en una base
 * desechable. Corregir una pregunta anterior solo se puede probar aquí: el esquema de fixtures t12f exige avanzar en
 * cada guardado.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InstitutionalAnswerBeforeAdvancingDbTest {
    private static final long PUPIL = 20;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private String url, user, password, database;
    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private NewEvaluationExecutionService execution;
    private long nextLog;

    private record Exam(long evaluation, long revision, long delivery) {}

    @BeforeAll
    void install() throws Exception {
        url = System.getProperty("spring.datasource.url", "");
        if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/chemicallab_t01_test"))
            throw new IllegalStateException("Requires the disposable loopback PostgreSQL of the DB tests.");
        user = System.getProperty("spring.datasource.username");
        password = System.getProperty("spring.datasource.password");
        database = "chemicallab_ra_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection admin = DriverManager.getConnection(url, user, password)) {
            admin.createStatement().execute("create database " + database);
        }
        source = new SingleConnectionDataSource(url.replace("chemicallab_t01_test", database), user, password, true);
        sql = new JdbcTemplate(source);
        sql.execute("""
            create table user_accounts(id bigint primary key, username varchar(80) not null, active boolean not null default true);
            create table account_sessions(id uuid primary key);
            create table system_logs(id bigint primary key, outcome text, action text, correlation_id uuid, actor_user_id bigint,
              target_id bigint, target_type text, description text);
            create table evaluations(id bigint); create table evaluation_assignments(id bigint); create table evaluation_attempts(id bigint);
            create table evaluation_questions(id bigint); create table evaluation_options(id bigint); create table evaluation_answers(id bigint);
            """);
        sql.execute(new ClassPathResource("db/runtime/evaluation-v1.sql").getContentAsString(StandardCharsets.UTF_8));
        sql.execute("""
            insert into user_accounts values(10,'autora'),(20,'alumna');
            insert into evaluation_runtime.institutions(name) values('Colegio');
            insert into evaluation_runtime.quotas(institution_id,max_rows,max_bytes) values(1,10000,10000000);
            insert into evaluation_runtime.periods(institution_id,name,valid_from,valid_until)
              values(1,'2026',now()-interval '30 days',now()+interval '300 days');
            insert into evaluation_runtime.classes(institution_id,period_id,code,name) values(1,1,'A','Química');
            insert into evaluation_runtime.memberships(institution_id,account_id,valid_from)
              values(1,10,now()-interval '9 days'),(1,20,now()-interval '9 days');
            insert into evaluation_runtime.roles(membership_id,institution_id,role,valid_from)
              values(1,1,'DOCENTE',now()-interval '9 days'),(2,1,'ESTUDIANTE',now()-interval '9 days');
            insert into evaluation_runtime.enrollments(institution_id,class_id,membership_id,account_id,valid_from,valid_until)
              values(1,1,2,20,now()-interval '9 days',now()+interval '99 days');
            """);
        var manager = new DataSourceTransactionManager(source);
        var runtime = new EvaluationRuntime(sql, json, mock(AccountSessionService.class), manager);
        var audit = mock(AuditLogWriter.class);
        doAnswer(call -> {
            SystemLog event = call.getArgument(0);
            event.setId(++nextLog);
            sql.update("insert into system_logs values(?,?,?,?,?,?,?,?)", event.getId(), event.getOutcome(), event.getAction(),
                event.getCorrelationId(), event.getActorUserId(), event.getTargetId(), event.getTargetType(), event.getDescription());
            return null;
        }).when(audit).persist(any());
        execution = new NewEvaluationExecutionService(sql, mock(Environment.class), mock(EvaluationDeliveryAccessService.class),
            mock(AccountSessionService.class), audit, mock(EntityManager.class), json, manager, runtime,
            new EvaluationRuntimeExecution(runtime, sql));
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
    void oneByOneNeedsTheCurrentAnswerAndAllowsCorrectingAPreviousOne() {
        var exam = exam("ONE_BY_ONE", 3600);
        long attempt = write(exam, null, "START", null, null).attemptId();
        rejected(() -> save(exam, attempt, 2, 3L, null), null);
        rejected(() -> save(exam, attempt, 1, null, "   "), "Faltan preguntas por responder.");

        save(exam, attempt, 1, null, "Primera versión");
        rejected(() -> save(exam, attempt, 2, null, null), "Faltan preguntas por responder.");
        save(exam, attempt, 1, null, "Corregida");
        assertThat(own(exam, attempt).currentQuestionIndex()).as("corregir no mueve el avance").isEqualTo(1);
        rejected(() -> save(exam, attempt, 1, null, ""), "Faltan preguntas por responder.");
        rejected(() -> write(exam, attempt, "SUBMIT", null, List.of()), "Faltan preguntas por responder.");

        save(exam, attempt, 2, 3L, null);
        save(exam, attempt, 1, null, "Corregida al final");
        save(exam, attempt, 2, 4L, null);
        var own = own(exam, attempt);
        assertThat(own.currentQuestionIndex()).isEqualTo(2);
        assertThat(own.answers()).extracting("answerText").containsExactly("Corregida al final", null);
        assertThat(own.answers()).extracting("selectedOptionId").containsExactly(null, 4L);
        assertThat(write(exam, attempt, "SUBMIT", null, List.of()).status()).isEqualTo("PENDING_MANUAL_REVIEW");
    }

    @Test
    void allAtOnceRejectsAManualSubmissionWithBlanksAndKeepsTheAttemptOpen() {
        var exam = exam("ALL_AT_ONCE", 3600);
        long attempt = write(exam, null, "START", null, null).attemptId();
        rejected(() -> write(exam, attempt, "SUBMIT", null, List.of(answer(exam, 1, null, "Texto"))), "Faltan preguntas por responder.");
        assertThat(own(exam, attempt).status()).isEqualTo("IN_PROGRESS");
        assertThat(write(exam, attempt, "SUBMIT", null, List.of(answer(exam, 1, null, "Texto"), answer(exam, 2, 3L, null))).status())
            .isEqualTo("PENDING_MANUAL_REVIEW");
    }

    @Test
    void timeoutAndExitStillCloseTheAttemptWithBlanks() throws Exception {
        for (String mode : List.of("ALL_AT_ONCE", "ONE_BY_ONE")) {
            var expiring = exam(mode, 2);
            long late = write(expiring, null, "START", null, null).attemptId();
            Thread.sleep(2300);
            assertThat(write(expiring, late, "SUBMIT", null, List.of()).status()).isEqualTo("PENDING_MANUAL_REVIEW");
            var left = exam(mode, 3600);
            long exited = write(left, null, "START", null, null).attemptId();
            assertThat(write(left, exited, "EXIT", null, null).status()).isEqualTo("PENDING_MANUAL_REVIEW");
        }
    }

    /** Pregunta 1 abierta no obligatoria; pregunta 2 de alternativas (3 correcta, 4 incorrecta). */
    private Exam exam(String mode, int seconds) {
        sql.execute("set session_replication_role = replica");
        try {
            long evaluation = sql.queryForObject("""
                insert into evaluation_runtime.resources(institution_id,origin_class_id,author_account_id,author_membership_id,max_attempts)
                values(1,1,10,1,1) returning id""", Long.class);
            long revision = sql.queryForObject("""
                insert into evaluation_runtime.revisions(resource_id,institution_id,revision_number,status,payload,published_at)
                values(?,1,1,'PUBLISHED',?::jsonb,now()-interval '2 days') returning id""", Long.class, evaluation, """
                {"resource":{"title":"Óxidos","max_attempts":1,"question_display_mode":"%s"},
                 "questions":[{"id":1,"question_text":"Explica","question_type":"OPEN_TEXT","points":10,"order_index":0,"required":false},
                  {"id":2,"question_text":"Elige","question_type":"MULTIPLE_CHOICE","points":10,"order_index":1,"required":false}],
                 "options":[{"id":3,"question_id":2,"option_text":"Sí","order_index":0,"correct":true},
                  {"id":4,"question_id":2,"option_text":"No","order_index":1,"correct":false}]}""".formatted(mode));
            long delivery = sql.queryForObject("""
                insert into evaluation_runtime.deliveries(resource_id,revision_id,institution_id,class_id,starts_at,due_at)
                values(?,?,1,1,now()-interval '1 day',clock_timestamp()+make_interval(secs=>?)) returning id""",
                Long.class, evaluation, revision, seconds);
            sql.update("""
                insert into evaluation_runtime.recipients(delivery_id,resource_id,revision_id,institution_id,class_id,enrollment_id,account_id)
                select ?,?,?,1,1,id,account_id from evaluation_runtime.enrollments""", delivery, evaluation, revision);
            return new Exam(evaluation, revision, delivery);
        } finally {
            sql.execute("set session_replication_role = origin");
        }
    }

    private Answer answer(Exam exam, long question, Long option, String text) {
        return new Answer(exam.revision, question, option, text);
    }

    private void save(Exam exam, long attempt, long question, Long option, String text) {
        write(exam, attempt, "SAVE", answer(exam, question, option, text), null);
    }

    private Receipt write(Exam exam, Long attempt, String command, Answer answer, List<Answer> answers) {
        return execution.write(pupil(), 1, 1, exam.evaluation, exam.delivery, exam.revision, attempt, command, null,
            UUID.randomUUID(), answer, answers, null, null, null);
    }

    private Attempt own(Exam exam, long attempt) {
        return (Attempt) execution.read(pupil(), 1, 1, exam.evaluation, exam.delivery, exam.revision, attempt, "own", null);
    }

    private static void rejected(Runnable call, String message) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, failure -> {
            assertThat(failure.getStatusCode().value()).isEqualTo(403);
            if (message != null) assertThat(failure.getReason()).isEqualTo(message);
        });
    }

    private static SessionPrincipal pupil() {
        SessionPrincipal actor = mock(SessionPrincipal.class);
        when(actor.userId()).thenReturn(PUPIL);
        when(actor.sessionId()).thenReturn(UUID.randomUUID());
        when(actor.role()).thenReturn(Role.INSTITUCIONAL);
        return actor;
    }
}
