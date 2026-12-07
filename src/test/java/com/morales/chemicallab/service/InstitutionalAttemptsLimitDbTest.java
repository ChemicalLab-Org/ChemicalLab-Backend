package com.morales.chemicallab.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.morales.chemicallab.entity.Role;
import com.morales.chemicallab.entity.SystemLog;
import com.morales.chemicallab.repository.AcademicRevisionRepository;
import com.morales.chemicallab.security.AccountSessionService;
import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.service.InstitutionalEvaluationAuthoringService.Action;
import com.morales.chemicallab.service.InstitutionalEvaluationAuthoringService.Scope;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;

import static com.morales.chemicallab.service.EvaluationDeliveryAccessService.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Cambio del límite de intentos con los contratos y disparadores reales (evaluation-v1 + attempts-v1) en una base
 * desechable. Solo la sesión y el guardado JPA de la auditoría se sustituyen; la fila de auditoría se inserta de verdad
 * porque el disparador diferido la exige en la misma transacción.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InstitutionalAttemptsLimitDbTest {
    private static final long SCHOOL = 1, OTHER_SCHOOL = 2, CLASS = 1, SIBLING = 2, FOREIGN = 3;
    private static final long AUTHOR = 10, COLLEAGUE = 11, OUTSIDER = 12, PUPIL = 20, PEER = 21;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private String url, user, password, database;
    private SingleConnectionDataSource source;
    private JdbcTemplate sql;
    private InstitutionalEvaluationAuthoringService authoring;
    private EvaluationRuntimeExecution execution;
    private long nextLog;
    private long evaluation, revision, delivery;

    @BeforeAll
    void install() throws Exception {
        url = System.getProperty("spring.datasource.url", "");
        if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/chemicallab_t01_test"))
            throw new IllegalStateException("Requires the disposable loopback PostgreSQL of the DB tests.");
        user = System.getProperty("spring.datasource.username");
        password = System.getProperty("spring.datasource.password");
        database = "chemicallab_al_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
        run("evaluation-v1");
        // Repetible: aplicarlo dos veces deja lo mismo.
        run("attempts-v1");
        run("attempts-v1");
        sql.execute("""
            insert into user_accounts values(10,'autora'),(11,'colega'),(12,'ajena'),(20,'alumna'),(21,'companera');
            insert into evaluation_runtime.institutions(name) values('Colegio'),('Otro colegio');
            insert into evaluation_runtime.quotas(institution_id,max_rows,max_bytes) values(1,10000,10000000),(2,10000,10000000);
            insert into evaluation_runtime.periods(institution_id,name,valid_from,valid_until)
              select id,'2026',now()-interval '30 days',now()+interval '300 days' from evaluation_runtime.institutions;
            insert into evaluation_runtime.classes(institution_id,period_id,code,name) values(1,1,'A','Química'),(1,1,'B','Química'),(2,2,'A','Química');
            insert into evaluation_runtime.memberships(institution_id,account_id,valid_from)
              values(1,10,now()-interval '9 days'),(1,11,now()-interval '9 days'),(2,12,now()-interval '9 days'),
                    (1,20,now()-interval '9 days'),(1,21,now()-interval '9 days');
            insert into evaluation_runtime.roles(membership_id,institution_id,role,valid_from)
              select id,institution_id,case when account_id<20 then 'DOCENTE' else 'ESTUDIANTE' end,now()-interval '9 days'
              from evaluation_runtime.memberships;
            insert into evaluation_runtime.roles(membership_id,institution_id,role,valid_from) values(1,1,'ADMIN_INSTITUCION',now()-interval '9 days');
            insert into evaluation_runtime.teaching(institution_id,class_id,membership_id,faculty,valid_from,valid_until)
              values(1,1,1,'RESPONSABLE',now()-interval '9 days',now()+interval '99 days'),
                    (1,1,2,'CO_DOCENTE',now()-interval '9 days',now()+interval '99 days'),
                    (1,2,1,'RESPONSABLE',now()-interval '9 days',now()+interval '99 days'),
                    (2,3,3,'RESPONSABLE',now()-interval '9 days',now()+interval '99 days');
            insert into evaluation_runtime.enrollments(institution_id,class_id,membership_id,account_id,valid_from,valid_until)
              values(1,1,4,20,now()-interval '9 days',now()+interval '99 days'),(1,1,5,21,now()-interval '9 days',now()+interval '99 days');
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
        var entities = mock(EntityManager.class);
        authoring = new InstitutionalEvaluationAuthoringService(sql, mock(Environment.class), mock(AccountSessionService.class),
            mock(AcademicRevisionRepository.class), audit, entities, json, manager, runtime,
            new EvaluationRuntimeAuthoring(runtime, sql, json, audit, entities));
        execution = new EvaluationRuntimeExecution(runtime, sql);
    }

    @AfterAll
    void drop() throws Exception {
        if (source != null) source.destroy();
        if (database == null) return;
        try (Connection admin = DriverManager.getConnection(url, user, password)) {
            admin.createStatement().execute("drop database if exists " + database + " with (force)");
        }
    }

    /** Evaluación publicada de un intento, entregada a dos alumnas que ya la terminaron y pueden ver la corrección. */
    @BeforeEach
    void finishedGroup() throws Exception {
        var created = authoring.write(actor(AUTHOR), new Scope(SCHOOL, CLASS, null, null), Action.CREATE,
            body(Map.of("payload", payload("Óxidos", 1))));
        evaluation = created.evaluationId();
        revision = created.revisionId();
        authoring.write(actor(AUTHOR), scope(CLASS), Action.PUBLISH, body(Map.of("expectedVersion", 1)));
        replica(() -> {
            delivery = sql.queryForObject("""
                insert into evaluation_runtime.deliveries(resource_id,revision_id,institution_id,class_id,starts_at,due_at)
                values(?,?,1,1,now()-interval '1 day',now()+interval '1 day') returning id""", Long.class, evaluation, revision);
            sql.update("""
                insert into evaluation_runtime.recipients(delivery_id,resource_id,revision_id,institution_id,class_id,enrollment_id,account_id)
                select ?,?,?,1,1,id,account_id from evaluation_runtime.enrollments""", delivery, evaluation, revision);
            graded(PUPIL, 1);
            graded(PEER, 1);
        });
    }

    @Test
    void raisingTheLimitAfterTheCorrectionWasShownReopensAttemptsKeepsGradesAndLocksTheReviewAgain() throws Exception {
        long first = attempt(PUPIL, 1);
        assertThat(correction(first)).isTrue();
        assertThatThrownBy(() -> start(PUPIL, 2)).isInstanceOf(DataAccessException.class).hasMessageContaining("F09 attempt budget");
        String grades = grades();

        assertThat(limit(AUTHOR, CLASS, 2).maxAttempts()).isEqualTo(2);

        assertThat(grades()).isEqualTo(grades);
        assertThat(correction(first)).isFalse();
        start(PUPIL, 2);
        assertThat(sql.queryForObject("select count(*) from evaluation_runtime.revisions where resource_id=?", Integer.class, evaluation))
            .as("cambiar los intentos no crea borradores").isEqualTo(1);
        assertThat(sql.queryForObject("select description from system_logs where action='ATTEMPTS_NEW_AUTHORING' and target_id=? and actor_user_id=?",
            String.class, evaluation, AUTHOR)).isEqualTo("ATTEMPTS_NEW_AUTHORING max_attempts 1->2");
        assertThat(contentLimit()).isEqualTo(2);
    }

    @Test
    void theLimitStaysBetweenOneAndTenAndNeverBelowTheAttemptsAlreadyUsed() throws Exception {
        for (int wrong : new int[]{0, 11, -1}) assertThat(status(() -> limit(AUTHOR, CLASS, wrong))).isEqualTo(400);
        limit(AUTHOR, CLASS, 3);
        replica(() -> graded(PEER, 2));
        assertThatThrownBy(() -> limit(AUTHOR, CLASS, 1)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("No puedes bajar de 2 intentos");
        assertThat(limit(AUTHOR, CLASS, 2).maxAttempts()).isEqualTo(2);
        assertThat(limit(AUTHOR, CLASS, 10).maxAttempts()).isEqualTo(10);
    }

    @Test
    void onlyWhoCanEditAndPublishThatEvaluationInItsSchoolMayChangeIt() throws Exception {
        assertThat(status(() -> limit(COLLEAGUE, CLASS, 2))).isEqualTo(403);
        assertThat(status(() -> limit(AUTHOR, SIBLING, 2))).as("otra sección").isEqualTo(403);
        assertThat(status(() -> limit(PUPIL, CLASS, 2))).isEqualTo(403);
        assertThat(status(() -> authoring.attempts(actor(OUTSIDER), new Scope(OTHER_SCHOOL, FOREIGN, evaluation, null),
            body(Map.of("maxAttempts", 2))))).as("otro colegio").isEqualTo(403);
        assertThat(status(() -> authoring.attempts(actor(OUTSIDER), new Scope(SCHOOL, CLASS, evaluation, null),
            body(Map.of("maxAttempts", 2))))).isEqualTo(403);

        // Poder editar borradores no alcanza: el límite rige de inmediato en lo ya publicado.
        grant("EDIT_DRAFT");
        assertThat(status(() -> limit(COLLEAGUE, CLASS, 2))).isEqualTo(403);
        var smuggled = Map.of("expectedVersion", 2, "payload", payload("Óxidos", 2));
        assertThat(status(() -> authoring.write(actor(COLLEAGUE), scope(CLASS), Action.SUCCESSOR, body(smuggled)))).isEqualTo(403);
        assertThat(stored()).isEqualTo(1);
        grant("PUBLISH");
        assertThat(limit(COLLEAGUE, CLASS, 2).maxAttempts()).isEqualTo(2);
    }

    @Test
    void editingAPublishedEvaluationIsOneStepAndAFailureLeavesNoDraft() throws Exception {
        replica(() -> graded(PEER, 2));
        var rejected = Map.of("expectedVersion", 2, "payload", payload("Óxidos y bases", 1));
        assertThat(status(() -> authoring.write(actor(AUTHOR), scope(CLASS), Action.SUCCESSOR, body(Map.of("expectedVersion", 9,
            "payload", payload("Óxidos y bases", 3)))))).isEqualTo(409);
        assertThat(stored()).as("un conflicto de versión deshace también el límite").isEqualTo(1);
        limit(AUTHOR, CLASS, 2);
        assertThat(status(() -> authoring.write(actor(AUTHOR), scope(CLASS), Action.SUCCESSOR, body(rejected)))).isEqualTo(409);
        assertThat(drafts()).isZero();

        var next = authoring.write(actor(AUTHOR), scope(CLASS), Action.SUCCESSOR,
            body(Map.of("expectedVersion", 2, "payload", payload("Óxidos y bases", 3))));
        assertThat(next.status()).isEqualTo("DRAFT");
        assertThat(sql.queryForObject("select payload->'resource'->>'title' from evaluation_runtime.revisions where id=?",
            String.class, next.revisionId())).isEqualTo("Óxidos y bases");
        assertThat(stored()).isEqualTo(3);
        assertThat(sql.queryForObject("select payload->'resource'->>'title' from evaluation_runtime.revisions where id=?",
            String.class, revision)).as("lo publicado no cambia").isEqualTo("Óxidos");
    }

    @Test
    void repeatingTheSameOperationDoesNotApplyItTwice() throws Exception {
        byte[] once = body(Map.of("maxAttempts", 2));
        var target = new Scope(SCHOOL, CLASS, evaluation, null);
        var receipt = authoring.attempts(actor(AUTHOR), target, once);
        limit(AUTHOR, CLASS, 4);
        assertThat(authoring.attempts(actor(AUTHOR), target, once)).isEqualTo(receipt);
        assertThat(stored()).isEqualTo(4);
    }

    @Test
    void theDatabaseStillRefusesAnyOtherChange() {
        assertThatThrownBy(() -> sql.update("update evaluation_runtime.resources set max_attempts=5 where id=?", evaluation))
            .as("sin comando de autoría").isInstanceOf(DataAccessException.class);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(source));
        for (String[] attempt : new String[][]{
                {"ATTEMPTS_NEW_AUTHORING", "origin_class_id=2"}, {"ATTEMPTS_NEW_AUTHORING", "max_attempts=0"},
                {"PUBLISH_NEW_AUTHORING", "max_attempts=5"}, {"START_NEW_EXECUTION", "max_attempts=5"}})
            assertThatThrownBy(() -> transaction.executeWithoutResult(tx -> {
                command(attempt[0], AUTHOR);
                sql.update("update evaluation_runtime.resources set " + attempt[1] + " where id=?", evaluation);
            })).as(attempt[0] + " " + attempt[1]).isInstanceOf(DataAccessException.class);
        assertThat(stored()).isEqualTo(1);
    }

    // ── Apoyo ─────────────────────────────────────────────────────────────

    private InstitutionalEvaluationAuthoringService.AttemptsLimit limit(long account, long clazz, int max) throws Exception {
        return authoring.attempts(actor(account), new Scope(SCHOOL, clazz, evaluation, null), body(Map.of("maxAttempts", max)));
    }

    private Scope scope(long clazz) { return new Scope(SCHOOL, clazz, evaluation, revision); }

    private byte[] body(Map<String, ?> fields) throws Exception {
        var body = new java.util.HashMap<String, Object>(fields);
        body.put("operationId", UUID.randomUUID());
        return json.writeValueAsBytes(body);
    }

    private static Map<String, Object> payload(String title, int max) {
        return Map.of("resource", Map.of("title", title, "max_attempts", max, "question_display_mode", "ALL_AT_ONCE"),
            "questions", java.util.List.of(Map.of("id", 1, "question_text", "¿Qué es?", "question_type", "OPEN_TEXT", "points", 4,
                "order_index", 0, "required", true, "active", true)), "options", java.util.List.of());
    }

    private int stored() {
        return sql.queryForObject("select max_attempts from evaluation_runtime.resources where id=?", Integer.class, evaluation);
    }

    private int drafts() {
        return sql.queryForObject("select count(*) from evaluation_runtime.revisions where resource_id=? and status='DRAFT'", Integer.class, evaluation);
    }

    private int contentLimit() {
        return (Integer) ((Map<?, ?>) authoring.content(actor(AUTHOR), scope(CLASS)).payload().get("resource")).get("max_attempts");
    }

    private String grades() {
        return sql.queryForObject("select jsonb_agg(to_jsonb(a) order by id)::text from evaluation_runtime.attempts a where resource_id=?",
            String.class, evaluation);
    }

    private long attempt(long account, int number) {
        return sql.queryForObject("select id from evaluation_runtime.attempts where resource_id=? and account_id=? and attempt_number=?",
            Long.class, evaluation, account, number);
    }

    private boolean correction(long attempt) {
        try {
            execution.resolve(actor(PUPIL), new Request(Contract.NEW, EvaluationDeliveryAccessService.Action.READ_CORRECTION,
                SCHOOL, CLASS, evaluation, delivery, revision, PUPIL, attempt));
            return true;
        } catch (ResponseStatusException locked) {
            return false;
        }
    }

    private void graded(long account, int number) {
        insertAttempt(account, number, "'GRADED',true,now(),now(),now()");
    }

    /** Inicio real ante los disparadores; se deshace al final para no exigir su recibo auditado. */
    private void start(long account, int number) {
        new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
            command("START_NEW_EXECUTION", account);
            insertAttempt(account, number, "'IN_PROGRESS',false,null,null,null");
            tx.setRollbackOnly();
        });
    }

    private void insertAttempt(long account, int number, String state) {
        sql.update("""
            insert into evaluation_runtime.attempts(resource_id,evaluation_id,institution_id,class_id,delivery_id,revision_id,recipient_id,
              account_id,enrollment_id,root_version,attempt_number,payload_checksum,configuration,question_order,started_at,deadline,
              status,grade_closed,submitted_at,graded_at,grade_closed_at)
            select r.resource_id,r.resource_id,1,1,r.delivery_id,r.revision_id,r.id,r.account_id,r.enrollment_id,1,?,v.payload_checksum,
              '{}','[]',now()-interval '1 hour',now()+interval '1 hour',%s
            from evaluation_runtime.recipients r join evaluation_runtime.revisions v on v.id=r.revision_id
            where r.delivery_id=? and r.account_id=?""".formatted(state), number, delivery, account);
    }

    private void command(String action, long account) {
        UUID id = UUID.randomUUID();
        sql.update("""
            insert into evaluation_runtime.operations(operation_id,institution_id,class_id,actor_id,evaluation_id,action,request_hash)
            values(?,1,1,?,?,?,repeat('0',64))""", id, account, evaluation, action);
        sql.queryForObject("select set_config('evaluation_runtime.operation',?,true)", String.class, id.toString());
    }

    private void grant(String faculty) {
        sql.update("""
            insert into evaluation_runtime.faculties(resource_id,institution_id,membership_id,faculty,granted_by_membership_id,valid_from,valid_until)
            values(?,1,2,?,1,now()-interval '1 hour',now()+interval '1 day')""", evaluation, faculty);
    }

    private void replica(Runnable facts) {
        sql.execute("set session_replication_role = replica");
        try { facts.run(); } finally { sql.execute("set session_replication_role = origin"); }
    }

    private void run(String contract) throws Exception {
        sql.execute(new ClassPathResource("db/runtime/" + contract + ".sql").getContentAsString(StandardCharsets.UTF_8));
    }

    private interface Call { void run() throws Exception; }

    private static int status(Call call) throws Exception {
        try { call.run(); } catch (ResponseStatusException ex) { return ex.getStatusCode().value(); }
        throw new AssertionError("Se esperaba un rechazo");
    }

    private static SessionPrincipal actor(long account) {
        SessionPrincipal actor = mock(SessionPrincipal.class);
        when(actor.userId()).thenReturn(account);
        when(actor.sessionId()).thenReturn(UUID.randomUUID());
        when(actor.role()).thenReturn(Role.INSTITUCIONAL);
        return actor;
    }
}
