package com.morales.chemicallab.service;

import com.morales.chemicallab.entity.*;
import com.morales.chemicallab.agreement.AgreementService;
import com.morales.chemicallab.repository.UserAccountRepository;
import com.morales.chemicallab.security.PasswordPolicy;
import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.security.audit.AuditContext;
import com.morales.chemicallab.security.audit.AuditSafety;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;
import com.morales.chemicallab.subscription.SubscriptionLedger;
import java.util.function.LongFunction;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
public class InstitutionalAdministration {
    private static final SecureRandom CLASS_CODE_RANDOM = new SecureRandom();
    private static final String CLASS_CODE_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String CLASS_CODE_DIGITS = "23456789";
    static final String ACADEMIC = "evaluation_runtime.";
    static final String ADMIN = "administration_runtime.";
    private static final String ADMINS = """
        from evaluation_runtime.memberships m
        join user_accounts u on u.id=m.account_id
        join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=m.institution_id
        cross join (select statement_timestamp() at) t
        where g.role='ADMIN_INSTITUCION' and
        """ + EvaluationRuntime.ROLE;

    private final JdbcTemplate jdbc;
    private final com.morales.chemicallab.security.PlatformAuthority platformAuthority;
    private final EvaluationRuntime runtime;
    private final AdministrationRuntimeContract contract;
    private final WhiteboardRuntimeContract boards;
    private final UserAccountRepository users;
    private final PasswordEncoder passwords;
    private final com.morales.chemicallab.security.AccountSessionService sessions;
    private final AuditLogWriter audit;
    private final AgreementService agreements;
    private final SubscriptionLedger subscriptions;

    public enum MemberRole { ADMIN_INSTITUCION, DOCENTE, ESTUDIANTE, GESTOR_USUARIOS, COORDINADOR_ACADEMICO }
    public enum MemberState { SUSPEND, RESUME, END }
    public enum Teaching { RESPONSABLE, CO_DOCENTE }
    public enum Faculty { EDIT_DRAFT, PUBLISH, ASSIGN }
    public enum Library {
        EVALUATIONS("evaluation_runtime."), CONTENT("content_runtime.");
        final String schema;
        Library(String schema) { this.schema = schema; }
    }

    public record Access(boolean adopted, boolean enabled, boolean platform) {}
    public record Roles(boolean schoolAdministrator, boolean teacher, boolean student, long teacherSchools,
                        String teacherSchoolName, List<TeachingSchool> schools) {}
    /**
     * Colegio donde la cuenta tiene el rol DOCENTE, con su estado actual: ACTIVE, SUSPENDED (colegio o
     * pertenencia suspendidos) o EXPIRED (pertenencia, rol o vigencia institucional terminados). Solo
     * describe pertenencias propias; no concede acceso, que cada petición vuelve a comprobar.
     */
    public record TeachingSchool(long institutionId, String name, String status) {}
    public record AccountCommand(UUID operationId, String username, String displayName,
                                 @Email @Size(max=254) String email, String temporaryPassword) {}
    public record AccountReceipt(long membershipId, String username) {}
    public record UsernameAvailability(boolean available) {}
    public record NewAccount(String username, String displayName) {}
    public record CreatedMember(long membershipId, String username, String temporaryPassword) {}
    public record Page(List<Map<String,Object>> items, Long nextAfter) {}
    public record NewClass(long periodId, Object grade, Object section) {}
    public record NewPeriod(String name, Instant from, Instant until) {}
    public record NewEpisode(long classId, long membershipId, Instant until) {}
    public record NewTeaching(long classId, long membershipId, Instant until, Teaching faculty) {}
    public record NewFaculty(long resourceId, long membershipId, Instant until, Faculty faculty) {}

    public void requireLegacyVerification(SessionPrincipal actor) {
        requirePlatform(actor);
        if (contract.coordinated()) throw conflict("Registra la verificación desde la ficha del colegio.");
    }

    public void requirePlatform(SessionPrincipal actor) {
        runtime.unit(actor, null, null, false, null, () -> platformOnly(actor, () -> null));
    }

    public Access access(SessionPrincipal actor) {
        boolean adopted = boards.installed();
        boolean enabled = adopted && contract.installed();
        return new Access(adopted, enabled, enabled && runtime.unit(actor, null, null, false, null, () -> platform(actor)));
    }

    public Roles roles(SessionPrincipal actor) {
        return available(actor, () -> rolesForActor(actor));
    }

    private Roles rolesForActor(SessionPrincipal actor) {
        var roles = jdbc.queryForObject("""
            select coalesce(bool_or(g.role in ('ADMIN_INSTITUCION','GESTOR_USUARIOS','COORDINADOR_ACADEMICO')),false),
                   coalesce(bool_or(g.role='DOCENTE'),false),
                   coalesce(bool_or(g.role='ESTUDIANTE'),false),
                   count(distinct m.institution_id) filter (where g.role='DOCENTE'),
                   case when count(distinct m.institution_id) filter (where g.role='DOCENTE') = 1
                        then max(i.name) filter (where g.role='DOCENTE') end
            from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
            join evaluation_runtime.institutions i on i.id=m.institution_id
            join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=m.institution_id
            cross join (select statement_timestamp() at) t
            where m.account_id=? and
            """ + EvaluationRuntime.ROLE, (rs, n) -> new Roles(rs.getBoolean(1), rs.getBoolean(2),
                    rs.getBoolean(3), rs.getLong(4), rs.getString(5), List.of()),
            actor.userId());
        var schools = jdbc.query("""
            with t as (select statement_timestamp() at)
            select i.id, i.name,
              case when not i.active or not m.active or not u.active then 'SUSPENDED'
                   when (m.valid_until is not null and m.valid_until<=t.at) or (g.valid_until is not null and g.valid_until<=t.at)
                     then 'EXPIRED' else 'ACTIVE' end
            from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
            join evaluation_runtime.institutions i on i.id=m.institution_id
            join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=m.institution_id
            cross join t
            where m.account_id=? and g.role='DOCENTE' and g.revoked_at is null and g.valid_from<=t.at and m.valid_from<=t.at
            order by i.name, i.id limit 50
            """, (rs, n) -> new TeachingSchool(rs.getLong(1), rs.getString(2), rs.getString(3)), actor.userId())
            .stream().map(school -> "ACTIVE".equals(school.status()) && subscriptions.blocked(school.institutionId())
                ? new TeachingSchool(school.institutionId(), school.name(), "EXPIRED") : school).toList();
        return new Roles(roles.schoolAdministrator(), roles.teacher(), roles.student(), roles.teacherSchools(),
            roles.teacherSchoolName(), schools);
    }

    public AccountReceipt createTeacher(SessionPrincipal actor, long institution, AccountCommand input) {
        return scoped(actor, institution, true, Capability.USERS, admin -> provision(actor, institution, 0, MemberRole.DOCENTE, input));
    }

    public AccountReceipt createSchoolStudent(SessionPrincipal actor, long institution, AccountCommand input) {
        return scoped(actor,institution,true,Capability.USERS,
                admin -> provision(actor,institution,0,MemberRole.ESTUDIANTE,input));
    }

    public record RosterSummary(long students, long createdEvaluations, long openEvaluations) {}
    public record RosterStudent(long enrollmentId, String displayName, String username) {}

    private static final String ROSTER_STUDENTS = """
        with t as (select statement_timestamp() at)
        select e.id, m.id membership_id, coalesce(n.display_name,u.username) display_name, u.username
        from evaluation_runtime.enrollments e
        join evaluation_runtime.memberships m on m.id=e.membership_id and m.institution_id=e.institution_id
        join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=m.institution_id
            and g.role='ESTUDIANTE'
        join user_accounts u on u.id=m.account_id
        left join administration_runtime.member_names n on n.membership_id=m.id and n.institution_id=m.institution_id
        cross join t
        where e.institution_id=? and e.class_id=? and %s and %s
        """.formatted(EvaluationRuntime.ROLE, EvaluationRuntime.EPISODE);

    public InstitutionalEvaluationCatalog.Page<RosterStudent> rosterStudents(
            SessionPrincipal actor, long institution, long clazz, long after, int limit) {
        if (after < 0 || limit < 1 || limit > 100) throw invalid("Revisa la paginación.");
        return available(actor, () -> {
            lock(institution, false);
            if (!runtime.rights(actor, institution, clazz).teacher()) throw denied();
            var students = jdbc.query(ROSTER_STUDENTS + " and e.id>? order by e.id limit ?",
                (rs, n) -> new RosterStudent(rs.getLong("id"), rs.getString("display_name"), rs.getString("username")),
                institution, clazz, after, limit + 1);
            return InstitutionalEvaluationCatalog.page(students, limit, RosterStudent::enrollmentId);
        });
    }

    public RosterSummary rosterSummary(SessionPrincipal actor, long institution, long clazz) {
        return available(actor, () -> {
            lock(institution, false);
            if (!runtime.rights(actor, institution, clazz).teacher()) throw denied();
            return jdbc.queryForObject("""
                with t as (select ?::bigint institution, ?::bigint clazz, ?::bigint actor, statement_timestamp() at)
                select (select count(distinct e.id) from evaluation_runtime.enrollments e
                    join evaluation_runtime.memberships m on m.id=e.membership_id
                    join evaluation_runtime.roles g on g.membership_id=m.id and g.role='ESTUDIANTE'
                    join user_accounts u on u.id=m.account_id
                    where e.institution_id=t.institution and e.class_id=t.clazz and %s and %s),
                  (select count(*) from evaluation_runtime.resources r where r.institution_id=t.institution
                    and r.origin_class_id=t.clazz and r.author_account_id=t.actor),
                  (select count(distinct d.resource_id) from evaluation_runtime.deliveries d
                    where d.institution_id=t.institution and d.class_id=t.clazz and d.starts_at<=t.at and d.due_at>t.at
                    and not %s)
                from t
                """.formatted(EvaluationRuntime.ROLE, EvaluationRuntime.EPISODE, runtime.closed("d.resource_id", "d.id")),
                (rs, n) -> new RosterSummary(rs.getLong(1), rs.getLong(2), rs.getLong(3)), institution, clazz, actor.userId());
        });
    }

    public AccountReceipt createStudent(SessionPrincipal actor, long institution, long clazz, AccountCommand input) {
        return available(actor, () -> {
            lock(institution, true);
            requireRosterTeacher(actor, institution, clazz);
            return provision(actor, institution, clazz, MemberRole.ESTUDIANTE, input);
        });
    }

    public UsernameAvailability rosterUsername(SessionPrincipal actor, long institution, long clazz, String username) {
        return available(actor, () -> {
            lock(institution, false);
            requireRosterTeacher(actor, institution, clazz);
            validateUsername(username);
            return new UsernameAvailability(!exists("select exists(select 1 from user_accounts where username=?)", username));
        });
    }

    public AccountReceipt resetRosterStudent(SessionPrincipal actor, long institution, long clazz, long enrollment,
                                              AccountCommand command) {
        return available(actor, () -> {
            lock(institution, true);
            long teacher = requireRosterTeacher(actor, institution, clazz);
            long student = id("""
                select membership_id from (
                """ + ROSTER_STUDENTS + """
                and e.id=? and not exists (
                    select 1 from evaluation_runtime.roles privileged
                    where privileged.membership_id=m.id and privileged.institution_id=m.institution_id
                        and privileged.role<>'ESTUDIANTE' and privileged.revoked_at is null
                        and (privileged.valid_until is null or privileged.valid_until>t.at)
                )
                ) student
                """, institution, clazz, enrollment);
            return resetMemberPassword(actor, institution, student, command, teacher, false, enrollment);
        });
    }

    private long requireRosterTeacher(SessionPrincipal actor, long institution, long clazz) {
        var rights = runtime.rights(actor, institution, clazz);
        // F02: a teacher may belong to several schools. Authority is per institution and class only.
        if (!rights.teacher()) throw denied();
        return rights.membership();
    }

    AccountReceipt provision(SessionPrincipal actor, long institution, long clazz, MemberRole role, AccountCommand input) {
        if (input.operationId() == null || !PasswordPolicy.valid(input.temporaryPassword())) {
            throw invalid("Indica una contraseña temporal válida y una operación.");
        }
        String email = input.email() == null || input.email().isBlank() ? null : input.email().strip();
        String digest = runtime.digest(runtime.encode(java.util.Arrays.asList(input.username(), input.displayName(), email)));
        jdbc.queryForObject("select pg_advisory_xact_lock(hashtextextended('chemical-lab/provision/'||?,0))",
                Object.class, input.operationId().toString());
        var rows = jdbc.query("""
            select r.membership_id,r.actor_id,r.institution_id,r.class_id,r.role,r.request_hash,u.username,u.password,u.temporary_password
            from administration_runtime.provision_receipts r join evaluation_runtime.memberships m on m.id=r.membership_id
            join user_accounts u on u.id=m.account_id where r.operation_id=?
            """, (rs, n) -> {
                if (rs.getLong("actor_id") != actor.userId() || rs.getLong("institution_id") != institution
                        || rs.getLong("class_id") != clazz || !role.name().equals(rs.getString("role"))
                        || !digest.equals(rs.getString("request_hash")) || !rs.getBoolean("temporary_password")
                        || !passwords.matches(input.temporaryPassword(), rs.getString("password"))) {
                    throw conflict("La operación ya se utilizó con otros datos o la contraseña temporal cambió.");
                }
                return new AccountReceipt(rs.getLong("membership_id"), rs.getString("username"));
            }, input.operationId());
        if (!rows.isEmpty()) return rows.get(0);
        if (role != MemberRole.ADMIN_INSTITUCION && subscriptions.blocked(institution)) {
            throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "La vigencia institucional terminó.");
        }
        var created = createMember(actor, institution, new NewAccount(input.username(), input.displayName()),
                input.temporaryPassword(), email);
        grantRole(actor, institution, created.membershipId(), role);
        if (clazz != 0) {
            var until = jdbc.queryForObject("""
                select p.valid_until from evaluation_runtime.classes c join evaluation_runtime.periods p on p.id=c.period_id
                where c.id=? and c.institution_id=?
                """, Timestamp.class, clazz, institution).toInstant();
            insertEpisode(actor, institution, new NewEpisode(clazz, created.membershipId(), until), null);
        }
        jdbc.update("""
            insert into administration_runtime.provision_receipts
            (operation_id,actor_id,institution_id,class_id,role,request_hash,membership_id) values(?,?,?,?,?,?,?)
            """, input.operationId(), actor.userId(), institution, clazz, role.name(), digest, created.membershipId());
        return new AccountReceipt(created.membershipId(), created.username());
    }

    public Page institutions(SessionPrincipal actor, boolean asPlatform, long after, int limit) {
        return available(actor, () -> asPlatform
            ? platformOnly(actor, () -> page("""
                    select i.id,i.name,i.active,exists(select 1 from evaluation_runtime.roles g
                      where g.institution_id=i.id and g.role='ADMIN_INSTITUCION') has_administrator
                    from evaluation_runtime.institutions i where i.id>?
                    """,
                    after, limit, "id"))
            : contract.coordinated() ? page("""
                select i.id,i.name,i.active,exists(
                  select 1 from administration_runtime.principals p
                  join evaluation_runtime.memberships m on m.id=p.membership_id and m.institution_id=p.institution_id
                  join user_accounts u on u.id=m.account_id
                  join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=m.institution_id
                  cross join (select statement_timestamp() at) t
                  where p.institution_id=i.id and m.account_id=? and g.role='ADMIN_INSTITUCION' and (%s)
                ) principal from evaluation_runtime.institutions i where exists(
                select 1 from evaluation_runtime.memberships m
                join user_accounts u on u.id=m.account_id
                join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=i.id
                left join administration_runtime.principals p on p.institution_id=i.id
                cross join (select statement_timestamp() at) t
                where m.account_id=? and m.institution_id=i.id and (%s) and (
                  g.role='ADMIN_INSTITUCION'
                  or g.role in ('GESTOR_USUARIOS','COORDINADOR_ACADEMICO'))) and i.id>?
                """.formatted(EvaluationRuntime.ROLE,EvaluationRuntime.ROLE),after,limit,"id",actor.userId(),actor.userId())
            : page("""
                select i.id,i.name,i.active from evaluation_runtime.institutions i where exists(
                    select 1
                """ + ADMINS + """
                    and m.account_id=? and m.institution_id=i.id)
                and i.id>?
                """, after, limit, "id", actor.userId()));
    }

    public record SchoolStatus(String administrative, String term, boolean verified, boolean accepted,
                               boolean paymentsEnabled) {}

    public SchoolStatus schoolStatus(SessionPrincipal actor, long institution) {
        return available(actor, () -> {
            if (!contract.coordinated()) throw denied();
            lock(institution, false);
            id("select m.id " + ADMINS + """
                and m.account_id=? and m.institution_id=? and exists (
                    select 1 from administration_runtime.principals p
                    where p.institution_id=m.institution_id and p.membership_id=m.id)
                """, actor.userId(), institution);
            boolean verified = verifiedPrincipal(institution);
            var access = subscriptions.platformAccess(institution);
            return new SchoolStatus(access.administrativeStatus(), access.term(), verified,
                    agreements.mayActivateInstitution(institution), subscriptions.allowsPayments());
        });
    }

    public long createInstitution(SessionPrincipal actor, String name, UUID operation) {
        return available(actor, () -> platformOnly(actor, () -> createInstitutionInTransaction(actor, name, operation)));
    }

    long createInstitutionInTransaction(SessionPrincipal actor, String name, UUID operation) {
        String label = label(name, 200);
        if (operation != null) {
            jdbc.queryForObject("select pg_advisory_xact_lock(hashtextextended('chemical-lab/new-school/'||?,0))",
                    Object.class, operation.toString());
            var existing = jdbc.query("""
                select actor_id,name,institution_id from administration_runtime.school_receipts where operation_id=?
                """, (rs, n) -> {
                    if (rs.getLong(1)!=actor.userId() || !label.equals(rs.getString(2))) {
                        throw conflict("La operación de alta ya se utilizó con otros datos.");
                    }
                    return rs.getLong(3);
                }, operation);
            if (!existing.isEmpty()) return existing.get(0);
        }
        long institution = id("insert into evaluation_runtime.institutions(name,active) values(?,?) returning id", label, !contract.coordinated() && !agreements.enabled());
        jdbc.update("insert into evaluation_runtime.quotas(institution_id,max_rows,max_bytes) values(?,10000,67108864)", institution);
        if (agreements.enabled()) agreements.installInstitutionalContract(institution, label);
        evidence(actor, institution, "INSTITUTION_CREATED", "Institution", institution, null);
        if (operation != null) jdbc.update("insert into administration_runtime.school_receipts values(?,?,?,?)",
                operation, actor.userId(), label, institution);
        return institution;
    }

    private boolean verifiedPrincipal(long institution) {
        return exists("""
                    select exists(select 1 from subscription_runtime.school s
                      join administration_runtime.principals p on p.institution_id=s.institution_id
                      join evaluation_runtime.memberships m on m.id=p.membership_id and m.active
                      join user_accounts u on u.id=m.account_id and u.active
                      where s.institution_id=? and m.valid_from<=statement_timestamp()
                        and (m.valid_until is null or m.valid_until>statement_timestamp())
                        and p.membership_id=(select case when r.valid_until is null or r.valid_until>statement_timestamp() then r.membership_id end
                          from administration_runtime.representation_reviews r where r.institution_id=p.institution_id
                          order by r.checked_at desc,r.operation_id desc limit 1))
                    """, institution);
    }

    public void institutionState(SessionPrincipal actor, long institution, boolean active) {
        available(actor, () -> platformOnly(actor, () -> {
            lock(institution, true);
            if (active && contract.coordinated() && !verifiedPrincipal(institution)) throw conflict("Completa la verificación antes de habilitar el colegio.");
            if (active && !agreements.mayActivateInstitution(institution)) {
                throw conflict("El director verificado debe aceptar las condiciones institucionales vigentes antes de habilitar el colegio.");
            }
            changed(jdbc.update("""
                update evaluation_runtime.institutions set active=? where id=? and active<>?
                """, active, institution, active));
            evidence(actor, institution, active ? "INSTITUTION_RESUMED" : "INSTITUTION_SUSPENDED", "Institution", institution, null);
            return null;
        }));
    }

    public record Representation(long membershipId, long accountId, String name, Long documentId, String documentTitle) {}

    public List<Representation> representation(SessionPrincipal actor, long institution) {
        return available(actor, () -> platformOnly(actor, () -> jdbc.query("""
            select m.id, m.account_id, coalesce(n.display_name,u.username), v.id, v.title
            from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
            join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=m.institution_id
            left join administration_runtime.member_names n on n.membership_id=m.id
            left join agreement_runtime.series s on s.institution_id=m.institution_id and s.kind='INSTITUTIONAL'
            left join agreement_runtime.current_versions v on v.series_id=s.id
            cross join (select statement_timestamp() at) t
            where m.institution_id=? and g.role='ADMIN_INSTITUCION' and
            """ + EvaluationRuntime.ROLE + " order by 3,4",
            (rs, n) -> new Representation(rs.getLong(1), rs.getLong(2), rs.getString(3),
                    rs.getObject(4, Long.class), rs.getString(5)), institution)));
    }

    public AccountReceipt issueFirstAdmin(SessionPrincipal actor, long institution, AccountCommand input) {
        return available(actor, () -> platformOnly(actor, () -> {
            lock(institution, true);
            if (!exists("select exists(select 1 from administration_runtime.provision_receipts where operation_id=?)", input.operationId())) {
                requireFirstAdministrator(institution);
            }
            var receipt = provision(actor, institution, 0, MemberRole.ADMIN_INSTITUCION, input);
            designateFirstLegacy(actor, institution, receipt.membershipId());
            return receipt;
        }));
    }

    public CreatedMember firstAdmin(SessionPrincipal actor, long institution, NewAccount request) {
        return available(actor, () -> platformOnly(actor, () -> {
            lock(institution, true);
            requireFirstAdministrator(institution);
            CreatedMember member = createMember(actor, institution, request);
            grantRole(actor, institution, member.membershipId(), MemberRole.ADMIN_INSTITUCION);
            designateFirstLegacy(actor, institution, member.membershipId());
            return member;
        }));
    }

    private void designateFirstLegacy(SessionPrincipal actor, long institution, long membership) {
        if (contract.coordinated() && jdbc.update("""
            insert into administration_runtime.principals values(?,?) on conflict do nothing
            """, institution,membership)==1) {
            evidence(actor,institution,"PRINCIPAL_DESIGNATED","InstitutionMembership",membership,membership);
        }
    }

    private void requireFirstAdministrator(long institution) {
        if (!exists("select exists(select 1 from evaluation_runtime.institutions where id=?)", institution)) throw denied();
        if (exists("""
            select exists(select 1 from evaluation_runtime.roles where institution_id=? and role='ADMIN_INSTITUCION')
            """, institution)) throw conflict("La institución ya tuvo un administrador.");
    }

    public AccountReceipt resetSchoolMember(SessionPrincipal actor, long institution, long membership, AccountCommand request) {
        return scoped(actor, institution, true, Capability.USERS, actorMember ->
                resetMemberPassword(actor, institution, membership, request, actorMember, false, null));
    }

    public AccountReceipt recoverSchoolDelivery(SessionPrincipal actor, long institution, UUID creation, AccountCommand request) {
        return scoped(actor, institution, true, Capability.USERS, actorMember -> {
            var members = jdbc.queryForList("""
                select membership_id from administration_runtime.provision_receipts
                where operation_id=? and institution_id=? and actor_id=? and class_id=0 and role in ('DOCENTE','ESTUDIANTE')
                """, Long.class, creation, institution, actor.userId());
            if (members.isEmpty()) throw conflict("No hay un alta confirmada para esta entrega.");
            return resetMemberPassword(actor, institution, members.get(0), request, actorMember, true, null);
        });
    }

    private AccountReceipt resetMemberPassword(SessionPrincipal actor, long institution, long membership,
                                               AccountCommand request, long actorMember, boolean pendingDelivery,
                                               Long enrollment) {
        restrictMember(institution,membership,actorMember);
        if (request.operationId()==null || !PasswordPolicy.valid(request.temporaryPassword())) throw invalid("Indica una contraseña temporal válida.");
        long account = id("""
            select m.account_id from evaluation_runtime.memberships m
            join user_accounts u on u.id=m.account_id join evaluation_runtime.roles g on g.membership_id=m.id
            cross join (select statement_timestamp() at) t
            where m.institution_id=? and m.id=? and g.role in ('DOCENTE','ESTUDIANTE') and
            """ + EvaluationRuntime.ROLE + " limit 1", institution,membership);
        if (exists("""
                select exists(select 1 from evaluation_runtime.memberships
                  where account_id=? and institution_id<>? and (valid_until is null or valid_until>statement_timestamp()))
                """, account, institution)) throw denied();
        var user = users.findById(account).orElseThrow(InstitutionalAdministration::denied);
        sessions.lock(user);
        if (pendingDelivery && !Boolean.TRUE.equals(user.getTemporaryPassword())) {
            throw conflict("La persona ya cambió su contraseña temporal.");
        }
        var replay=jdbc.queryForList("""
            select operator_id,institution_id,membership_id from administration_runtime.ordinary_recoveries where operation_id=?
            """,request.operationId());
        if (!replay.isEmpty()) {
            var receipt=replay.get(0);
            if (!receipt.get("operator_id").equals(actor.userId()) || !receipt.get("institution_id").equals(institution)
                    || !receipt.get("membership_id").equals(membership) || !Boolean.TRUE.equals(user.getTemporaryPassword())
                    || !passwords.matches(request.temporaryPassword(),user.getPassword())) {
                throw conflict("La operación ya se usó o la contraseña temporal cambió.");
            }
        } else {
            user.setPassword(passwords.encode(request.temporaryPassword()));
            user.setTemporaryPassword(true);
            users.saveAndFlush(user);
            jdbc.update("insert into administration_runtime.ordinary_recoveries values(?,?,?,?)",
                    request.operationId(),institution,membership,actor.userId());
            if (enrollment != null) {
                evidence(actor, institution, "TEACHER_PASSWORD_RESET", "Enrollment", enrollment, membership);
            } else {
                evidence(actor, institution, "ORDINARY_PASSWORD_RESET", "InstitutionMembership", membership, membership);
            }
        }
        return new AccountReceipt(membership,user.getUsername());
    }

    public CreatedMember member(SessionPrincipal actor, long institution, NewAccount request) {
        return scoped(actor, institution, true, Capability.ROLES, admin -> createMember(actor, institution, request));
    }

    private CreatedMember createMember(SessionPrincipal actor, long institution, NewAccount request) {
        return createMember(actor, institution, request, PasswordPolicy.temporary(), null);
    }

    private CreatedMember createMember(SessionPrincipal actor, long institution, NewAccount request, String temporary, String email) {
        String username = request.username();
        validateUsername(username);
        String name = label(request.displayName(), 200);
        var accounts = jdbc.queryForList("""
            insert into user_accounts(username,email,password,role,active,temporary_password,credentials_version,created_at)
            values(?,?,?,'INSTITUCIONAL',true,true,0,localtimestamp)
            on conflict (username) do nothing returning id
            """, Long.class, username, email, passwords.encode(temporary));
        if (accounts.isEmpty()) throw conflict("Ese nombre de usuario ya existe. Elige otro o usa una sugerencia.");
        long account = accounts.get(0);
        long membership = id("""
            insert into evaluation_runtime.memberships(institution_id,account_id,valid_from)
            values(?,?,statement_timestamp()) returning id
            """, institution, account);
        jdbc.update("insert into administration_runtime.member_names values(?,?,?)", membership, institution, name);
        evidence(actor, institution, "MEMBERSHIP_CREATED", "InstitutionMembership", membership, membership);
        return new CreatedMember(membership, username, temporary);
    }

    private static void validateUsername(String username) {
        if (username == null || !username.matches("[\\p{L}0-9][\\p{L}\\p{M}0-9._-]{2,63}")) {
            throw invalid("Usa un identificador nuevo de 3 a 64 caracteres sin espacios.");
        }
    }

    public record Rename(String displayName) {}

    public void rename(SessionPrincipal actor, long institution, long membership, Rename request) {
        scoped(actor, institution, true, Capability.USERS, admin -> {
            restrictMember(institution, membership, admin);
            changed(jdbc.update("""
                insert into administration_runtime.member_names(membership_id,institution_id,display_name)
                select id,institution_id,? from evaluation_runtime.memberships
                where institution_id=? and id=? and (valid_until is null or valid_until>statement_timestamp())
                on conflict(membership_id) do update set display_name=excluded.display_name
                """, label(request.displayName(), 200), institution, membership));
            evidence(actor, institution, "MEMBER_RENAMED", "InstitutionMembership", membership, membership);
            return null;
        });
    }

    public void membershipState(SessionPrincipal actor, long institution, long membership, MemberState state) {
        scoped(actor, institution, true, Capability.USERS, admin -> {
            require(ACADEMIC + "memberships", institution, membership);
            restrictMember(institution,membership,admin);
            changeMembershipState(actor, institution, membership, state);
            return null;
        });
    }

    void changeMembershipState(SessionPrincipal actor, long institution, long membership, MemberState state) {
            if (state != MemberState.RESUME) retainAdministrator(institution, membership);
            String update = switch (state) {
                case SUSPEND -> "set active=false where active and (valid_until is null or valid_until>statement_timestamp())";
                case RESUME -> "set active=true where not active and (valid_until is null or valid_until>statement_timestamp())";
                case END -> """
                    set active=false, valid_until=greatest(statement_timestamp(), valid_from+interval '1 microsecond')
                    where valid_until is null or valid_until>statement_timestamp()
                    """;
            };
            changed(jdbc.update("update evaluation_runtime.memberships " + update + " and id=? and institution_id=?",
                    membership, institution));
            if (state == MemberState.END) {
                endMembershipRelations(institution, membership, "teaching");
                endMembershipRelations(institution, membership, "enrollments");
                for (String table : List.of(ACADEMIC + "roles", ACADEMIC + "faculties", "content_runtime.faculties")) {
                    jdbc.update("update " + table + " set revoked_at=statement_timestamp() "
                        + "where membership_id=? and institution_id=? and revoked_at is null", membership, institution);
                }
            }
            evidence(actor, institution, "MEMBERSHIP_" + state.name(), "InstitutionMembership", membership, membership);
    }

    public long role(SessionPrincipal actor, long institution, long membership, MemberRole role) {
        return scoped(actor, institution, true, Capability.ROLES, admin -> {
            if (role != MemberRole.DOCENTE && role != MemberRole.ESTUDIANTE) throw denied();
            if (contract.coordinated()) restrictMember(institution, membership, admin);
            return grantRole(actor, institution, membership, role);
        });
    }

    long grantRole(SessionPrincipal actor, long institution, long membership, MemberRole role) {
        if (!exists("""
            select exists(select 1 from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
                where m.id=? and m.institution_id=? and m.active and u.active and m.valid_from<=statement_timestamp()
                and (m.valid_until is null or m.valid_until>statement_timestamp()))
            """, membership, institution)) throw denied();
        long grant = id("""
            insert into evaluation_runtime.roles(membership_id,institution_id,role,valid_from)
            values(?,?,?,statement_timestamp()) returning id
            """, membership, institution, role.name());
        if (role == MemberRole.DOCENTE) {
            // The existing evaluation/board engine requires a profile FK. Runtime grants supply authority.
            jdbc.update("""
                insert into teacher_profiles(user_id,names,last_names)
                select u.id,'Docente','#'||u.id from evaluation_runtime.memberships m
                join user_accounts u on u.id=m.account_id
                where m.id=? and m.institution_id=? and u.role='INSTITUCIONAL'
                on conflict(user_id) do nothing
                """, membership, institution);
        }
        evidence(actor, institution, "ROLE_GRANTED_" + role.name(), "MembershipRoleGrant", grant, membership);
        return grant;
    }

    public void revokeRole(SessionPrincipal actor, long institution, long membership, MemberRole role) {
        scoped(actor, institution, true, Capability.ROLES, admin -> {
            require(ACADEMIC + "memberships", institution, membership);
            if (contract.coordinated()) restrictMember(institution,membership,admin);
            if (role == MemberRole.ADMIN_INSTITUCION) {
                throw denied();
            }
            revokeGrantedRole(actor, institution, membership, role);
            return null;
        });
    }

    void revokeGrantedRole(SessionPrincipal actor, long institution, long membership, MemberRole role) {
            long grant = id("""
                update evaluation_runtime.roles set revoked_at=statement_timestamp()
                where membership_id=? and institution_id=? and role=? and revoked_at is null returning id
                """, membership, institution, role.name());
            if (role == MemberRole.DOCENTE) endMembershipRelations(institution, membership, "teaching");
            if (role == MemberRole.ESTUDIANTE) endMembershipRelations(institution, membership, "enrollments");
            evidence(actor, institution, "ROLE_REVOKED_" + role.name(), "MembershipRoleGrant", grant, membership);
    }

    private void retainAdministrator(long institution, long membership) {
        if (exists("select exists(select 1 " + ADMINS + " and m.id=? and m.institution_id=?)", membership, institution)
                && !exists("select exists(select 1 " + ADMINS + " and m.id<>? and m.institution_id=?)", membership, institution)) {
            throw conflict("La institución necesita al menos otro administrador vigente.");
        }
    }

    private void endMembershipRelations(long institution, long membership, String table) {
        jdbc.update("update " + ACADEMIC + table + " set ended_at=statement_timestamp() "
                + "where institution_id=? and membership_id=? and ended_at is null", institution, membership);
    }

    public long period(SessionPrincipal actor, long institution, NewPeriod request) {
        return scoped(actor, institution, true, Capability.ACADEMIC, admin -> {
            if (request.from() == null || request.until() == null || !request.until().isAfter(request.from())
                    || !request.until().isAfter(runtime.now())) throw invalid("Revisa las fechas del período.");
            long period = id("""
                insert into evaluation_runtime.periods(institution_id,name,valid_from,valid_until) values(?,?,?,?) returning id
                """, institution, label(request.name(), 200), Timestamp.from(request.from()), Timestamp.from(request.until()));
            evidence(actor, institution, "PERIOD_CREATED", "AcademicPeriod", period, null);
            return period;
        });
    }

    public long createClass(SessionPrincipal actor, long institution, NewClass request) {
        return scoped(actor, institution, true, Capability.ACADEMIC, admin -> {
            if (!(request.grade() instanceof Integer grade) || grade < 1 || grade > 5) {
                throw invalid("Selecciona un grado de 1.º a 5.º de secundaria.");
            }
            String section = request.section() instanceof String input ? input.strip() : "";
            if (!section.matches("[\\p{L}0-9][\\p{L}\\p{M}0-9 -]{0,19}")) {
                throw invalid("Usa hasta 20 caracteres para la sección: letras, números, espacios o guiones.");
            }
            String name = "Química · " + grade + ".º " + section;
            if (!exists("""
                select exists(select 1 from evaluation_runtime.periods where id=? and institution_id=?
                    and open and valid_until>statement_timestamp())
                """, request.periodId(), institution)) throw denied();
            long clazz = insertClass(institution, request.periodId(), name);
            evidence(actor, institution, "CLASS_CREATED", "AcademicClass", clazz, null);
            return clazz;
        });
    }

    private long insertClass(long institution, long period, String name) {
        for (int attempt = 0; attempt < 20; attempt++) {
            var generated = new StringBuilder(6);
            for (int pair = 0; pair < 3; pair++) {
                generated.append(CLASS_CODE_LETTERS.charAt(CLASS_CODE_RANDOM.nextInt(CLASS_CODE_LETTERS.length())));
                generated.append(CLASS_CODE_DIGITS.charAt(CLASS_CODE_RANDOM.nextInt(CLASS_CODE_DIGITS.length())));
            }
            String code = generated.toString();
            // The institution lock does not serialize creations in different schools.
            boolean locked = Boolean.TRUE.equals(jdbc.queryForObject("""
                select pg_try_advisory_xact_lock(hashtextextended('chemical-lab/class-code/'||?,0))
                """, Boolean.class, code));
            if (!locked) continue;
            var rows = jdbc.queryForList("""
                insert into evaluation_runtime.classes(institution_id,period_id,code,name)
                select ?,?,?,? where not exists (select 1 from evaluation_runtime.classes where upper(code)=?)
                on conflict (period_id,code) do nothing returning id
                """, Long.class, institution, period, code, name, code);
            if (!rows.isEmpty()) return rows.get(0);
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "No se pudo generar un código de sección. Inténtalo de nuevo.");
    }

    public void close(SessionPrincipal actor, long institution, long target, boolean period) {
        scoped(actor, institution, true, Capability.ACADEMIC, admin -> {
            String table = period ? "periods" : "classes";
            String flag = period ? "open" : "active";
            changed(jdbc.update("update " + ACADEMIC + table + " set " + flag + "=false where id=? and institution_id=? and " + flag,
                    target, institution));
            evidence(actor, institution, period ? "PERIOD_CLOSED" : "CLASS_CLOSED", period ? "AcademicPeriod" : "AcademicClass", target, null);
            return null;
        });
    }

    public long episode(SessionPrincipal actor, long institution, NewEpisode request, Teaching faculty) {
        return scoped(actor, institution, true, Capability.ACADEMIC, admin -> insertEpisode(actor, institution, request, faculty));
    }

    long insertEpisode(SessionPrincipal actor, long institution, NewEpisode request, Teaching faculty) {
        long membership = request.membershipId();
        long clazz = request.classId();
        String table = faculty == null ? "enrollments" : "teaching";
        String type = faculty == null ? "Enrollment" : "TeachingAssignment";
        String role = faculty == null ? "ESTUDIANTE" : "DOCENTE";
        var closes = jdbc.queryForList("""
            select p.valid_until from evaluation_runtime.classes c
            join evaluation_runtime.periods p on p.id=c.period_id and p.institution_id=c.institution_id
            join evaluation_runtime.institutions i on i.id=c.institution_id
            cross join (select statement_timestamp() at) t
            where c.id=? and c.institution_id=? and %s
            """.formatted(EvaluationRuntime.CLASS), Timestamp.class, clazz, institution);
        if (closes.isEmpty()) throw denied();
        Instant periodEnd = closes.get(0).toInstant();
        Instant until = request.until() == null ? periodEnd : request.until();
        if (!until.isAfter(runtime.now())) throw invalid("Indica una fecha de fin futura.");
        if (until.isAfter(periodEnd)) throw invalid("La fecha de fin debe ser igual o anterior al cierre del período.");
        // The scope lock serializes writers and prevents re-admitting an enrolled account.
        if (faculty == null && exists("""
            select exists(select 1 from evaluation_runtime.enrollments where institution_id=? and class_id=? and membership_id=?)
            """, institution, clazz, membership)) throw conflict("La matrícula ya tiene un episodio.");
        String column = faculty == null ? "account_id" : "faculty";
        String value = faculty == null ? "u.id" : "?";
        var args = new java.util.ArrayList<Object>();
        if (faculty != null) args.add(faculty.name());
        args.addAll(List.of(Timestamp.from(until), clazz, institution, membership, role, Timestamp.from(until)));
        long episode = id("""
            insert into evaluation_runtime.%s(institution_id,class_id,membership_id,%s,valid_from,valid_until)
            select m.institution_id,c.id,m.id,%s,t.at,least(?,p.valid_until,m.valid_until,g.valid_until)
            from evaluation_runtime.classes c join evaluation_runtime.periods p on p.id=c.period_id
            join evaluation_runtime.institutions i on i.id=c.institution_id
            join evaluation_runtime.memberships m on m.institution_id=i.id
            join user_accounts u on u.id=m.account_id
            join evaluation_runtime.roles g on g.membership_id=m.id
            cross join (select statement_timestamp() at) t
            where c.id=? and i.id=? and m.id=? and g.role=? and t.at<? and %s and %s returning id
            """.formatted(table, column, value, EvaluationRuntime.ROLE, EvaluationRuntime.CLASS), args.toArray());
        evidence(actor, institution, faculty == null ? "ENROLLMENT_CREATED" : "TEACHING_ASSIGNED", type, episode, membership);
        return episode;
    }

    public void endEpisode(SessionPrincipal actor, long institution, long episode, boolean teaching) {
        scoped(actor, institution, true, Capability.ACADEMIC, admin -> {
            String table = teaching ? "teaching" : "enrollments";
            long member = id("update " + ACADEMIC + table + " " + """
                set ended_at=statement_timestamp() where id=? and institution_id=? and ended_at is null returning membership_id
                """, episode, institution);
            evidence(actor, institution, teaching ? "TEACHING_ENDED" : "ENROLLMENT_ENDED",
                    teaching ? "TeachingAssignment" : "Enrollment", episode, member);
            return null;
        });
    }

    public long faculty(SessionPrincipal actor, long institution, Library library, NewFaculty request) {
        return scoped(actor, institution, true, Capability.CONTENT, admin -> {
            require(library.schema + "resources", institution, request.resourceId());
            if (request.until() == null || !request.until().isAfter(runtime.now())) throw invalid("Indica una fecha de fin futura.");
            long grant = id("insert into " + library.schema + """
                faculties(resource_id,institution_id,membership_id,faculty,granted_by_membership_id,valid_from,valid_until)
                select ?,m.institution_id,m.id,?,?,t.at,least(?,m.valid_until)
                from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
                cross join (select statement_timestamp() at) t
                where m.id=? and m.institution_id=? and m.active and u.active and m.valid_from<=t.at
                    and (m.valid_until is null or m.valid_until>t.at) returning id
                """, request.resourceId(), request.faculty().name(), admin, Timestamp.from(request.until()), request.membershipId(), institution);
            evidence(actor, institution, library.name() + "_FACULTY_GRANTED", "ResourceManagerGrant", grant, request.membershipId());
            return grant;
        });
    }

    public void revokeFaculty(SessionPrincipal actor, long institution, Library library, long grant) {
        scoped(actor, institution, true, Capability.CONTENT, admin -> {
            long member = id("update " + library.schema + """
                faculties set revoked_at=statement_timestamp()
                where id=? and institution_id=? and revoked_at is null returning membership_id
                """, grant, institution);
            evidence(actor, institution, library.name() + "_FACULTY_REVOKED", "ResourceManagerGrant", grant, member);
            return null;
        });
    }

    enum Capability { GENERAL, USERS, ACADEMIC, ROLES, CONTENT }

    <T> T scoped(SessionPrincipal actor, long institution, boolean writing, LongFunction<T> work) {
        return scoped(actor,institution,writing,Capability.GENERAL,work);
    }

    <T> T scoped(SessionPrincipal actor, long institution, boolean writing, Capability capability, LongFunction<T> work) {
        return available(actor, () -> {
            lock(institution, writing);
            if (!contract.coordinated()) {
                long member = id("select m.id " + ADMINS + """
                    and m.account_id=? and m.institution_id=?
                    and exists(select 1 from evaluation_runtime.institutions i where i.id=m.institution_id and i.active)
                    """, actor.userId(), institution);
                return work.apply(member);
            }
            long member = id("""
                select m.id from evaluation_runtime.memberships m
                join user_accounts u on u.id=m.account_id
                join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=m.institution_id
                join evaluation_runtime.institutions i on i.id=m.institution_id and i.active
                left join administration_runtime.principals p on p.institution_id=i.id
                cross join (select statement_timestamp() at) t
                where m.account_id=? and m.institution_id=? and %s and (
                  g.role='ADMIN_INSTITUCION'
                  or (g.role='GESTOR_USUARIOS' and ? in ('GENERAL','USERS'))
                  or (g.role='COORDINADOR_ACADEMICO' and ? in ('GENERAL','ACADEMIC'))
                ) limit 1
                """.formatted(EvaluationRuntime.ROLE),actor.userId(),institution,capability.name(),capability.name());
            return work.apply(member);
        });
    }

    // Both the paged directory and mutations use the same membership boundary.
    // The caller binds the acting membership, already authorized by scoped().
    String manageableMember() {
        String ordinary = """
            m.id<>acting_member.id and (m.valid_until is null or m.valid_until>statement_timestamp())
            and exists(select 1 from user_accounts account where account.id=m.account_id and account.role<>'ADMINISTRADOR')
            """;
        if (!contract.coordinated()) return ordinary;
        return ordinary + """
            and not exists(select 1 from evaluation_runtime.roles g where g.institution_id=m.institution_id
                and g.membership_id=m.id and g.role='ADMIN_INSTITUCION' and g.revoked_at is null
                and (g.valid_until is null or g.valid_until>statement_timestamp()))
            and not exists(select 1 from administration_runtime.principals p
                           where p.institution_id=m.institution_id and p.membership_id=m.id)
            and (not exists(select 1 from evaluation_runtime.roles privileged
                            where privileged.institution_id=m.institution_id and privileged.membership_id=m.id
                              and privileged.revoked_at is null
                              and (privileged.valid_until is null or privileged.valid_until>statement_timestamp())
                              and privileged.role in ('ADMIN_INSTITUCION','GESTOR_USUARIOS','COORDINADOR_ACADEMICO'))
                 or exists(select 1 from administration_runtime.principals p
                           where p.institution_id=m.institution_id and p.membership_id=acting_member.id))
            """;
    }

    private void restrictMember(long institution, long membership, long actorMember) {
        if (!exists("""
                select exists(select 1 from evaluation_runtime.memberships m
                cross join (select ?::bigint id) acting_member
                where m.institution_id=? and m.id=? and
                """ + manageableMember() + ")", actorMember, institution, membership)) throw denied();
    }

    public record Permissions(boolean users, boolean academic, boolean roles, boolean library) {}

    public Permissions permissions(SessionPrincipal actor, long institution) {
        return scoped(actor,institution,false,member -> {
            if (!contract.coordinated()) return new Permissions(true,true,true,true);
            return jdbc.queryForObject("""
                select bool_or(g.role in ('ADMIN_INSTITUCION','GESTOR_USUARIOS')),
                       bool_or(g.role in ('ADMIN_INSTITUCION','COORDINADOR_ACADEMICO')),
                       bool_or(g.role='ADMIN_INSTITUCION'), bool_or(g.role='ADMIN_INSTITUCION')
                from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
                join evaluation_runtime.roles g on g.membership_id=m.id
                left join administration_runtime.principals p on p.institution_id=m.institution_id
                cross join (select statement_timestamp() at) t
                where m.id=? and %s group by p.membership_id,m.id
                """.formatted(EvaluationRuntime.ROLE), (rs,n) -> new Permissions(rs.getBoolean(1),rs.getBoolean(2),
                    rs.getBoolean(3),rs.getBoolean(4)), member);
        });
    }

    void lock(long institution, boolean writing) {
        String function = writing ? "pg_advisory_xact_lock" : "pg_advisory_xact_lock_shared";
        jdbc.queryForObject("select " + function + "(evaluation_runtime.institution_lock(?))", Object.class, institution);
    }

    <T> T available(SessionPrincipal actor, Supplier<T> work) {
        if (!boards.installed() || !contract.installed()) throw denied();
        return runtime.unit(actor, null, null, false, null, work);
    }

    private boolean platform(SessionPrincipal actor) {
        return platformAuthority.allows(actor);
    }

    <T> T platformOnly(SessionPrincipal actor, Supplier<T> work) {
        if (!platform(actor)) throw denied();
        return work.get();
    }

    void evidence(SessionPrincipal actor, long institution, String action, String targetType, long target, Long subject) {
        var log = SystemLog.builder().eventType(LogEventType.ADMIN_ACTION).category(LogCategory.ADMIN)
            .severity(LogSeverity.INFO).outcome("SUCCESS").actorUserId(actor.userId())
            .actorRole(actor.role()).actorUsername(AuditSafety.text(actor.username(), 100))
            .targetType(targetType).targetId(target).action(action).description(action)
            .metadata("institutionId=" + institution).correlationId(AuditContext.correlation()).build();
        audit.persist(log);
        jdbc.update("insert into administration_runtime.changes values(?,?,?,?,?,?)",
                log.getId(), institution, actor.userId(), subject, action, target);
    }

    void require(String table, long institution, long target) {
        if (!exists("select exists(select 1 from " + table + " where institution_id=? and id=?)", institution, target)) throw denied();
    }

    Page page(String query, long after, int limit, String order, Object... filters) {
        if (after < 0 || limit < 1 || limit > 40) throw invalid("Página inválida.");
        var args = new java.util.ArrayList<>(List.of(filters));
        args.add(after);
        args.add(limit + 1);
        var rows = jdbc.queryForList(query + " order by " + order + " limit ?", args.toArray());
        return page(rows, limit);
    }

    static Page page(List<Map<String,Object>> rows, int limit) {
        var items = List.copyOf(rows.subList(0, Math.min(rows.size(), limit)));
        return new Page(items, rows.size() > limit ? ((Number)items.get(items.size()-1).get("id")).longValue() : null);
    }

    long id(String query, Object... args) {
        var rows = jdbc.queryForList(query, Long.class, args);
        if (rows.size() != 1) throw denied();
        return rows.get(0);
    }

    boolean exists(String query, Object... args) {
        return Boolean.TRUE.equals(jdbc.queryForObject(query, Boolean.class, args));
    }

    private static void changed(int rows) {
        if (rows != 1) throw conflict("El estado ya cambió o la operación está fuera del ámbito.");
    }

    static String label(String value, int max) {
        String label = value == null ? "" : value.strip();
        if (label.isEmpty() || !label.equals(AuditSafety.text(label, max))) throw invalid("Revisa el nombre o código.");
        return label;
    }

    static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "No tienes permiso para esta operación.");
    }

    static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
