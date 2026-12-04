package com.morales.chemicallab.service;

import com.morales.chemicallab.agreement.AgreementReviews;
import com.morales.chemicallab.agreement.AgreementService;
import com.morales.chemicallab.entity.LogEventType;
import com.morales.chemicallab.repository.UserAccountRepository;
import com.morales.chemicallab.security.AccountSessionService;
import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.security.files.FileValidationService;
import com.morales.chemicallab.security.files.ValidatedFile;
import com.morales.chemicallab.subscription.SubscriptionLedger;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static com.morales.chemicallab.service.InstitutionalAdministration.*;

@Service
@RequiredArgsConstructor
public class PlatformSchools {
    private final InstitutionalAdministration admin;
    private final AdministrationRuntimeContract contract;
    private final AgreementService agreements;
    private final AgreementReviews reviews;
    private final SubscriptionLedger subscriptions;
    private final JdbcTemplate jdbc;
    private final FileValidationService files;
    private final UserAccountRepository accounts;
    private final AccountSessionService sessions;
    private final PasswordEncoder passwords;
    private final AuditLogService audit;
    private final EvaluationRuntime runtime;

    @Value("${app.jwt.secret}")
    private String serverKey;

    public record Registration(@NotNull UUID operationId, @NotBlank @Size(max=200) String name,
                               @NotBlank @Size(max=64) String username, @NotBlank @Size(max=200) String displayName,
                               @Email @Size(max=254) String email, boolean verified) {}
    public record Issued(long institutionId, String username, String temporaryPassword) {}
    public record Verification(@NotNull UUID operationId, boolean confirmed, OffsetDateTime validUntil) {}
    public record Delivery(@NotNull UUID operationId, boolean recovery, boolean support) {}
    public record Designation(long membershipId) {}
    public record Recovery(@NotNull UUID operationId, @NotBlank @Size(max=500) String reason, boolean confirmed) {}
    public record Rename(@NotBlank @Size(max=200) String name) {}
    public record Document(UUID id, String filename, OffsetDateTime createdAt, long size) {}
    public record CourtesySchool(long id, String name, String administrativeStatus) {}
    public record Download(String filename, byte[] data) {}
    public record Administrator(long membershipId, String name, String username, boolean principal,
                                boolean schoolAdministrator, List<String> roles, boolean canDesignate) {}
    public record Detail(Map<String,Object> school, List<Administrator> administrators, List<Document> documents,
                         long teachers, long students) {}

    private record Principal(long membershipId, long accountId) {}

    private static final String SCHOOLS = """
        select i.id,i.name,i.active,(s.institution_id is not null) verified,
          (p.membership_id is not null) has_principal,s.trial_start,s.trial_end,
          coalesce((select r.membership_id=p.membership_id and (r.valid_until is null or r.valid_until>statement_timestamp())
             from administration_runtime.representation_reviews r where r.institution_id=i.id
             order by r.checked_at desc,r.operation_id desc limit 1),false) representation_verified
        from evaluation_runtime.institutions i
        left join subscription_runtime.school s on s.institution_id=i.id
        left join administration_runtime.principals p on p.institution_id=i.id
        """;

    public Page schools(SessionPrincipal actor, String search, boolean onlyVerified, long after, int limit) {
        return platform(actor, () -> {
            String filter = search(search);
            var result = admin.page(SCHOOLS + " where (strpos(lower(i.name),?)>0 or ?='') and (not ? or s.institution_id is not null) and i.id>?",
                    after, limit, "id", filter, filter, onlyVerified);
            result.items().forEach(this::annotate);
            return result;
        });
    }

    public Detail detail(SessionPrincipal actor, long school) {
        return platform(actor, () -> {
            admin.lock(school, false);
            var institution = jdbc.queryForList(SCHOOLS + " where i.id=?", school).stream().findFirst()
                    .orElseThrow(InstitutionalAdministration::denied);
            annotate(institution);
            var administrators = jdbc.query("""
                select m.id, coalesce(n.display_name,nullif(concat_ws(' ',tprofile.names,tprofile.last_names),''),u.username),u.username,
                       exists(select 1 from administration_runtime.principals p where p.membership_id=m.id),
                       bool_or(g.role='ADMIN_INSTITUCION'), string_agg(distinct g.role,',' order by g.role),
                       u.role='INSTITUCIONAL' and not exists(select 1 from evaluation_runtime.memberships other
                         where other.account_id=m.account_id and other.institution_id<>m.institution_id
                           and (other.valid_until is null or other.valid_until>statement_timestamp()))
                from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
                join evaluation_runtime.roles g on g.membership_id=m.id and g.institution_id=m.institution_id
                left join administration_runtime.member_names n on n.membership_id=m.id
                left join teacher_profiles tprofile on tprofile.user_id=u.id and u.role='DOCENTE'
                cross join (select statement_timestamp() at) t
                where m.institution_id=? and g.role in ('ADMIN_INSTITUCION','GESTOR_USUARIOS','COORDINADOR_ACADEMICO') and
                """ + EvaluationRuntime.ROLE + """
                group by m.id,n.display_name,tprofile.names,tprofile.last_names,u.username,u.role order by 2,3
                """,
                (rs,n) -> new Administrator(rs.getLong(1),rs.getString(2),rs.getString(3),
                    rs.getBoolean(4),rs.getBoolean(5),List.of(rs.getString(6).split(",")),rs.getBoolean(7)), school);
            var documents = jdbc.query("""
                select id,filename,created_at,octet_length(bytes) from administration_runtime.private_school_documents
                where institution_id=? order by created_at desc,id desc
                """, (rs,n) -> document(rs), school);
            return jdbc.queryForObject("""
                select count(distinct m.id) filter (where g.role='DOCENTE'),
                       count(distinct m.id) filter (where g.role='ESTUDIANTE')
                from evaluation_runtime.memberships m join evaluation_runtime.roles g on g.membership_id=m.id
                join user_accounts u on u.id=m.account_id cross join (select statement_timestamp() at) t
                where m.institution_id=? and
                """ + EvaluationRuntime.ROLE, (rs,n) -> new Detail(institution, administrators, documents,
                    rs.getLong(1),rs.getLong(2)), school);
        });
    }

    public Issued register(SessionPrincipal actor, Registration command, MultipartFile attachment) {
        admin.requirePlatform(actor);
        ValidatedFile document = attachment == null ? null : files.schoolDocument(attachment);
        return platform(actor, () -> {
            UUID operation = command.operationId();
            String fingerprint = runtime.digest(runtime.encode(Arrays.asList(
                    command.name(), command.username(), command.displayName(), command.email(), command.verified(),
                    document == null ? null : document.fileName(), document == null ? null : java.util.HexFormat.of().formatHex(hash(document.data())))));
            operationLock("registration", operation);
            var replay = jdbc.query("""
                select actor_id, institution_id, request_hash from administration_runtime.registration_receipts where operation_id=?
                """, (rs,n) -> {
                    if (rs.getLong(1)!=actor.userId() || !fingerprint.equals(rs.getString(3))) throw changedOperation();
                    return rs.getLong(2);
                }, operation);
            boolean existing = !replay.isEmpty();
            long school = existing ? replay.get(0) : admin.createInstitutionInTransaction(actor, command.name(), operation);
            admin.lock(school, true);
            String temporary = temporary("registration", actor, school, operation);
            var account = admin.provision(actor, school, 0, MemberRole.ADMIN_INSTITUCION,
                    new AccountCommand(operation, command.username(), command.displayName(), command.email(), temporary));
            if (!existing) {
                setPrincipal(actor, school, account.membershipId());
                if (command.verified()) verifyLocked(actor, school, new Verification(operation, true, null));
                if (document != null) saveDocument(actor, school, operation, document);
                jdbc.update("insert into administration_runtime.registration_receipts values(?,?,?,?)",
                        operation,actor.userId(),school,fingerprint);
            }
            return new Issued(school, account.username(), temporary);
        });
    }

    public Issued delivery(SessionPrincipal actor, Delivery command) {
        return platform(actor, () -> readDelivery(actor, command, true));
    }

    public void deliveryStatus(SessionPrincipal actor, Delivery command) {
        platform(actor, () -> readDelivery(actor, command, false));
    }

    private Issued readDelivery(SessionPrincipal actor, Delivery command, boolean reveal) {
        if (command.support()) return readSupportDelivery(actor, command.operationId(), reveal);
        String kind = command.recovery() ? "recovery" : "registration";
        // The status check waits for the issuing operation without acquiring school or account locks.
        if (!reveal) operationLock(kind, command.operationId());
        String lookup = command.recovery() ? """
            select r.institution_id,r.membership_id from administration_runtime.principal_recoveries r
            where r.operation_id=? and r.operator_id=?
            """ : """
            select r.institution_id,p.membership_id from administration_runtime.registration_receipts r
            join administration_runtime.provision_receipts p on p.operation_id=r.operation_id
            where r.operation_id=? and r.actor_id=?
            """;
        var receipt = jdbc.queryForList(lookup, command.operationId(), actor.userId()).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No hay una entrega pendiente."));
        long school = ((Number)receipt.get("institution_id")).longValue();
        long membership = ((Number)receipt.get("membership_id")).longValue();
        if (reveal) admin.lock(school,false);
        Principal principal = recoverablePrincipal(school, membership);
        var user = accounts.findById(principal.accountId()).orElseThrow(InstitutionalAdministration::denied);
        if (reveal) sessions.lock(user);
        String temporary = temporary(kind,actor,school,command.operationId());
        if (!Boolean.TRUE.equals(user.getActive()) || !Boolean.TRUE.equals(user.getTemporaryPassword())
                || !passwords.matches(temporary,user.getPassword())) throw changedOperation();
        return reveal ? new Issued(school,user.getUsername(),temporary) : null;
    }

    Issued readSupportDelivery(SessionPrincipal actor, UUID operation, boolean reveal) {
        requireSupport();
        if (!reveal) operationLock("support", operation);
        var receipt = jdbc.queryForList("""
            select institution_id,membership_id from administration_runtime.support_operations
            where operation_id=? and actor_id=? and action='CREATE'
            """, operation, actor.userId()).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No hay una entrega pendiente."));
        long school = ((Number)receipt.get("institution_id")).longValue();
        long membership = ((Number)receipt.get("membership_id")).longValue();
        if (reveal) admin.lock(school, false);
        long account = admin.id("""
            select m.account_id from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
            where m.institution_id=? and m.id=? and m.active and m.valid_from<=statement_timestamp()
              and (m.valid_until is null or m.valid_until>statement_timestamp()) and u.role='INSTITUCIONAL'
            """, school, membership);
        var user = accounts.findById(account).orElseThrow(InstitutionalAdministration::denied);
        if (reveal) sessions.lock(user);
        String password = temporary("support", actor, school, operation);
        if (!Boolean.TRUE.equals(user.getActive()) || !Boolean.TRUE.equals(user.getTemporaryPassword())
                || !passwords.matches(password, user.getPassword())) throw changedOperation();
        return reveal ? new Issued(school, user.getUsername(), password) : null;
    }

    void requireSupport() {
        if (!contract.supportInstalled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "La gestión de usuarios de plataforma aún no está instalada.");
    }

    public void rename(SessionPrincipal actor, long school, Rename command) {
        platform(actor, () -> {
            admin.lock(school, true);
            String name = label(command.name(), 200);
            if (jdbc.update("update evaluation_runtime.institutions set name=? where id=?", name, school) != 1) throw denied();
            admin.evidence(actor, school, "INSTITUTION_UPDATED", "Institution", school, null);
            return null;
        });
    }

    public void designate(SessionPrincipal actor, long school, Designation command) {
        platform(actor, () -> {
            admin.lock(school, true);
            long membership = command.membershipId();
            if (!admin.exists("""
                select exists(select 1 from evaluation_runtime.memberships m
                  join user_accounts u on u.id=m.account_id
                  join evaluation_runtime.roles g on g.membership_id=m.id
                  cross join (select statement_timestamp() at) t
                  where m.institution_id=? and m.id=? and u.role='INSTITUCIONAL'
                    and g.role in ('ADMIN_INSTITUCION','GESTOR_USUARIOS','COORDINADOR_ACADEMICO')
                    and not exists(select 1 from evaluation_runtime.memberships other
                      where other.account_id=m.account_id and other.institution_id<>m.institution_id
                        and (other.valid_until is null or other.valid_until>statement_timestamp()))
                    and
                """ + EvaluationRuntime.ROLE + ")", school, membership)) throw denied();
            var current = principals(school);
            if (!current.isEmpty() && current.get(0).membershipId() == membership) return null;
            String reference = reference(UUID.randomUUID());
            for (Principal previous : current) {
                for (long version : versions(school)) {
                    reviews.director(actor.userId(), school, previous.membershipId(), new AgreementReviews.DirectorInput(
                            version, AgreementReviews.DirectorResult.REVOKED, reference, null, UUID.randomUUID()));
                }
                if (verified(school)) subscriptions.recordAuthority(school, previous.accountId(), actor.userId(), reference, null);
            }
            if (!admin.exists("""
                select exists(select 1 from evaluation_runtime.roles where membership_id=? and institution_id=?
                  and role='ADMIN_INSTITUCION' and revoked_at is null and (valid_until is null or valid_until>statement_timestamp()))
                """,membership,school)) admin.grantRole(actor,school,membership,MemberRole.ADMIN_INSTITUCION);
            for (Principal previous : current) {
                jdbc.update("""
                    update evaluation_runtime.roles set revoked_at=statement_timestamp()
                    where membership_id=? and institution_id=? and role='ADMIN_INSTITUCION' and revoked_at is null
                    """,previous.membershipId(),school);
                admin.evidence(actor,school,"PRINCIPAL_REPLACED","InstitutionMembership",previous.membershipId(),previous.membershipId());
            }
            setPrincipal(actor, school, membership);
            return null;
        });
    }

    public void verify(SessionPrincipal actor, long school, Verification command) {
        platform(actor, () -> {
            admin.lock(school, true);
            verifyLocked(actor, school, command);
            return null;
        });
    }

    private void verifyLocked(SessionPrincipal actor, long school, Verification command) {
        if (!command.confirmed()) throw invalid("Confirma la revisión de la solicitud y de la representación.");
        Principal principal = principal(school);
        operationLock("representation", command.operationId());
        var replay = jdbc.query("""
            select institution_id,membership_id,operator_id,valid_until from administration_runtime.representation_reviews
            where operation_id=?
            """, (rs,n) -> {
                var until = rs.getObject(4, OffsetDateTime.class);
                if (rs.getLong(1)!=school || rs.getLong(2)!=principal.membershipId() || rs.getLong(3)!=actor.userId()
                        || !(until == null ? command.validUntil()==null : command.validUntil()!=null && until.isEqual(command.validUntil()))) {
                    throw changedOperation();
                }
                return true;
            }, command.operationId());
        if (!replay.isEmpty()) return;
        if (command.validUntil()!=null && !command.validUntil().isAfter(OffsetDateTime.now())) {
            throw invalid("La fecha de vigencia debe estar en el futuro.");
        }
        var current = versions(school);
        if (current.isEmpty()) throw conflict("Publica las condiciones institucionales antes de verificar.");
        String reference = reference(command.operationId());
        if (!verified(school)) subscriptions.verifySchool(school, actor.userId(), reference);
        for (long version : current) {
            reviews.director(actor.userId(), school, principal.membershipId(), new AgreementReviews.DirectorInput(
                    version, AgreementReviews.DirectorResult.VERIFIED, reference, command.validUntil(), UUID.randomUUID()));
        }
        subscriptions.recordPrincipalAuthority(school, principal.accountId(), actor.userId(), reference, command.validUntil());
        jdbc.update("insert into administration_runtime.representation_reviews(operation_id,institution_id,membership_id,operator_id,valid_until) values(?,?,?,?,?)",
                command.operationId(),school,principal.membershipId(),actor.userId(),command.validUntil());
        admin.evidence(actor, school, "REPRESENTATION_VERIFIED", "InstitutionMembership", principal.membershipId(), principal.membershipId());
    }

    public Issued recover(SessionPrincipal actor, long school, Recovery command) {
        return platform(actor, () -> resetPrincipal(actor,school,null,command));
    }

    public Issued recoverUser(SessionPrincipal actor, long membership, Recovery command) {
        return platform(actor, () -> {
            long school = jdbc.queryForList("""
                select institution_id from evaluation_runtime.memberships where id=?
                """, Long.class, membership).stream().findFirst().orElseThrow(InstitutionalAdministration::denied);
            return resetPrincipal(actor,school,membership,command);
        });
    }

    private Issued resetPrincipal(SessionPrincipal actor, long school, Long membership, Recovery command) {
        if (!command.confirmed()) throw invalid("Confirma que verificaste la solicitud de recuperación.");
        String reason = label(command.reason(), 500);
        admin.lock(school, true);
        Principal principal = recoverablePrincipal(school,membership);
        var user = accounts.findById(principal.accountId()).orElseThrow(InstitutionalAdministration::denied);
        sessions.lock(user);
        if (!Boolean.TRUE.equals(user.getActive())) throw denied();
        operationLock("recovery", command.operationId());
        String temporary = temporary("recovery", actor, school, command.operationId());
        var replay = jdbc.query("""
            select institution_id,membership_id,operator_id,reason from administration_runtime.principal_recoveries where operation_id=?
            """, (rs,n) -> {
                if (rs.getLong(1)!=school || rs.getLong(2)!=principal.membershipId() || rs.getLong(3)!=actor.userId()
                        || !reason.equals(rs.getString(4)) || !Boolean.TRUE.equals(user.getTemporaryPassword())
                        || !passwords.matches(temporary,user.getPassword())) throw changedOperation();
                return true;
            }, command.operationId());
        if (replay.isEmpty()) {
            user.setPassword(passwords.encode(temporary));
            user.setTemporaryPassword(true);
            accounts.saveAndFlush(user);
            jdbc.update("insert into administration_runtime.principal_recoveries(operation_id,institution_id,membership_id,operator_id,reason) values(?,?,?,?,?)",
                    command.operationId(),school,principal.membershipId(),actor.userId(),reason);
            audit.recordWarning(LogEventType.PASSWORD_RESET, "UserAccount", user.getId(), null,null,null,"institutionId=" + school);
            admin.evidence(actor, school, "PRINCIPAL_RECOVERED", "InstitutionMembership", principal.membershipId(), principal.membershipId());
        }
        return new Issued(school,user.getUsername(),temporary);
    }

    public Document upload(SessionPrincipal actor, long school, UUID operation, MultipartFile file) {
        admin.requirePlatform(actor);
        var validated = files.schoolDocument(file);
        return platform(actor, () -> {
            admin.lock(school, true);
            if (!admin.exists("select exists(select 1 from evaluation_runtime.institutions where id=?)", school)) throw denied();
            return saveDocument(actor, school, operation, validated);
        });
    }

    public Download download(SessionPrincipal actor, long school, UUID id) {
        return platform(actor, () -> jdbc.query("""
                select filename,bytes from administration_runtime.private_school_documents where institution_id=? and id=?
                """, (rs,n) -> new Download(rs.getString(1),rs.getBytes(2)), school,id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"No se encontró ese PDF.")));
    }

    private static final String RECOVERABLE_PRINCIPAL = """
        u.active and u.role='INSTITUCIONAL' and m.active and m.valid_from<=statement_timestamp()
          and (m.valid_until is null or m.valid_until>statement_timestamp())
          and exists(select 1 from administration_runtime.principals p
                     where p.institution_id=m.institution_id and p.membership_id=m.id)
          and exists(select 1 from evaluation_runtime.roles g
                     where g.institution_id=m.institution_id and g.membership_id=m.id and g.role='ADMIN_INSTITUCION'
                     and g.revoked_at is null and g.valid_from<=statement_timestamp()
                     and (g.valid_until is null or g.valid_until>statement_timestamp()))
        """;

    private Principal recoverablePrincipal(long school, Long membership) {
        return jdbc.query("""
            select m.id,m.account_id from evaluation_runtime.memberships m
            join user_accounts u on u.id=m.account_id
            where m.institution_id=? and (?::bigint is null or m.id=?) and
            """ + RECOVERABLE_PRINCIPAL,
                (rs,n) -> new Principal(rs.getLong(1),rs.getLong(2)), school, membership, membership)
                .stream().findFirst().orElseThrow(InstitutionalAdministration::denied);
    }

    public List<CourtesySchool> courtesySchools(SessionPrincipal actor, String search) {
        return platform(actor, () -> jdbc.query("""
            select i.id,i.name,%s administrative_status
            from subscription_runtime.school s join evaluation_runtime.institutions i on i.id=s.institution_id
            where strpos(lower(i.name),?)>0 order by lower(i.name),i.id limit 10
            """.formatted(SubscriptionLedger.PLATFORM_ADMINISTRATIVE_STATUS),
            (rs,n) -> new CourtesySchool(rs.getLong(1),rs.getString(2),rs.getString(3)), search(search)));
    }

    public Page users(SessionPrincipal actor, String query, String school, long after, int limit) {
        return platform(actor, () -> admin.page("""
            select m.id, i.id institution_id, i.name school,
              coalesce(n.display_name,nullif(concat_ws(' ',t.names,t.last_names,s.names,s.last_names),''),u.username) name,u.username,
              (%s) can_recover,
              u.active account_active, m.active and m.valid_from<=statement_timestamp()
                and (m.valid_until is null or m.valid_until>statement_timestamp()) membership_active,
              m.valid_from<=statement_timestamp() and (m.valid_until is null or m.valid_until>statement_timestamp()) membership_current,
              u.role<>'ADMINISTRADOR' and not exists(select 1 from administration_runtime.platform_authority a
                where a.account_id=u.id) can_manage,
              exists(select 1 from administration_runtime.principals p where p.institution_id=m.institution_id
                and p.membership_id=m.id) principal,
              coalesce((select string_agg(g.role,', ' order by g.role) from evaluation_runtime.roles g
                where g.membership_id=m.id and g.revoked_at is null and g.valid_from<=statement_timestamp()
                  and (g.valid_until is null or g.valid_until>statement_timestamp())), '') roles
            from evaluation_runtime.memberships m join evaluation_runtime.institutions i on i.id=m.institution_id
            join user_accounts u on u.id=m.account_id left join administration_runtime.member_names n on n.membership_id=m.id
            left join teacher_profiles t on t.user_id=u.id and u.role='DOCENTE'
            left join student_profiles s on s.user_id=u.id and u.role='ESTUDIANTE'
            where strpos(lower(concat_ws(' ',u.username,n.display_name)),?)>0
              and strpos(lower(i.name),?)>0 and m.id>?
            """.formatted(RECOVERABLE_PRINCIPAL), after, limit, "id", search(query),search(school)));
    }

    private Document saveDocument(SessionPrincipal actor, long school, UUID operation, ValidatedFile file) {
        operationLock("document", operation);
        var previous = jdbc.query("""
            select id,filename,created_at,octet_length(bytes),institution_id,operator_id,(bytes=?) same
            from administration_runtime.private_school_documents where operation_id=?
            """, (rs,n) -> {
                if (rs.getLong(5)!=school || rs.getLong(6)!=actor.userId() || !rs.getBoolean(7)
                        || !file.fileName().equals(rs.getString(2))) throw changedOperation();
                return document(rs);
            }, file.data(), operation);
        if (!previous.isEmpty()) return previous.get(0);
        return jdbc.queryForObject("""
            insert into administration_runtime.private_school_documents(institution_id,operation_id,operator_id,filename,bytes)
            values(?,?,?,?,?) returning id,filename,created_at,octet_length(bytes)
            """, (rs,n) -> document(rs), school,operation,actor.userId(),file.fileName(),file.data());
    }

    private static Document document(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Document(rs.getObject(1, UUID.class),rs.getString(2),rs.getObject(3, OffsetDateTime.class),rs.getLong(4));
    }

    private void annotate(Map<String,Object> row) {
        long school = ((Number) row.get("id")).longValue();
        row.put("contract_accepted", agreements.mayActivateInstitution(school));
        var access = subscriptions.platformAccess(school);
        row.put("administrative_status",access.administrativeStatus());
        row.put("term",access.term());
        row.put("courtesy_until",access.courtesyUntil());
        row.put("next_courtesy_start",access.nextCourtesyStart());
    }

    private boolean verified(long school) {
        return admin.exists("select exists(select 1 from subscription_runtime.school where institution_id=?)", school);
    }

    private List<Long> versions(long school) {
        return jdbc.queryForList("""
            select v.id from agreement_runtime.current_versions v join agreement_runtime.series s on s.id=v.series_id
            where s.institution_id=? and s.kind='INSTITUTIONAL' order by s.id
            """, Long.class, school);
    }

    private List<Principal> principals(long school) {
        return jdbc.query("""
            select p.membership_id,m.account_id from administration_runtime.principals p
            join evaluation_runtime.memberships m on m.id=p.membership_id
            where p.institution_id=?
            """, (rs,n) -> new Principal(rs.getLong(1),rs.getLong(2)), school);
    }

    private Principal principal(long school) {
        return principals(school).stream().findFirst().orElseThrow(() -> conflict("Designa primero a un administrador principal."));
    }

    private void setPrincipal(SessionPrincipal actor, long school, long membership) {
        jdbc.update("""
            insert into administration_runtime.principals values(?,?)
            on conflict(institution_id) do update set membership_id=excluded.membership_id
            """, school,membership);
        admin.evidence(actor, school, "PRINCIPAL_DESIGNATED", "InstitutionMembership", membership, membership);
    }

    <T> T platform(SessionPrincipal actor, Supplier<T> work) {
        return admin.available(actor, () -> admin.platformOnly(actor, () -> {
            if (!contract.coordinated()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "La administración coordinada aún no está instalada.");
            return work.get();
        }));
    }

    void operationLock(String kind, UUID operation) {
        jdbc.queryForObject("select pg_advisory_xact_lock(hashtextextended(?,0))",
                Object.class, "chemical-lab/platform/" + kind + "/" + operation);
    }

    String temporary(String kind, SessionPrincipal actor, long school, UUID operation) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(serverKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String context = "ChemicalLab temporary credential v1/" + kind + "/" + actor.userId() + "/" + school + "/" + operation;
            return "Cl!" + Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(context.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("No se pudo emitir la credencial temporal.", ex);
        }
    }

    private static byte[] hash(byte[] data) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 no disponible.", ex);
        }
    }

    private static String reference(UUID operation) {
        return "REV-" + operation.toString().toUpperCase(Locale.ROOT);
    }

    static String search(String value) {
        return value == null || value.isBlank() ? "" : label(value, 120).toLowerCase(Locale.ROOT);
    }

    static ResponseStatusException changedOperation() {
        return conflict("La operación ya se usó o la contraseña temporal cambió.");
    }
}
