package com.morales.chemicallab.service;

import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.subscription.SubscriptionLedger;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.morales.chemicallab.service.InstitutionalAdministration.*;

@Service
@RequiredArgsConstructor
public class PlatformUserSupport {
    private static final String CURRENT_GRANT = """
        from evaluation_runtime.roles where membership_id=? and institution_id=?
          and revoked_at is null and valid_from<=statement_timestamp()
          and (valid_until is null or valid_until>statement_timestamp())
        """;
    private final PlatformSchools platform;
    private final AdministrationRuntimeContract contract;
    private final InstitutionalAdministration administration;
    private final EvaluationRuntime runtime;
    private final SubscriptionLedger subscriptions;
    private final JdbcTemplate jdbc;

    public record Availability(boolean enabled) {}
    public record Create(@NotNull UUID operationId, @NotBlank @Size(max=64) String username,
                         @NotBlank @Size(max=200) String displayName, @Email @Size(max=254) String email,
                         @NotNull MemberRole role, Long sectionId, @NotBlank @Size(max=500) String reason) {}
    public record Edit(@NotNull UUID operationId, @NotBlank @Size(max=200) String displayName,
                       @Size(min=1,max=4) Set<@NotNull MemberRole> roles, Long sectionId,
                       @NotBlank @Size(max=500) String reason) {}
    public record State(@NotNull UUID operationId, @NotNull Boolean active, boolean confirmed,
                        @NotBlank @Size(max=500) String reason) {}
    public record Section(long id, String code, String name) {}
    private record Membership(boolean active, boolean accountActive, boolean protectedAdministrator) {}

    public Availability availability(SessionPrincipal actor) {
        return platform.platform(actor, () -> new Availability(contract.supportInstalled()));
    }

    public List<PlatformSchools.CourtesySchool> schools(SessionPrincipal actor, String search) {
        return platform.platform(actor, () -> {
            platform.requireSupport();
            return jdbc.query("""
                select i.id,i.name,'ENABLED' from evaluation_runtime.institutions i
                where i.active and strpos(lower(i.name),?)>0 order by lower(i.name),i.id limit 10
                """, (rs,n) -> new PlatformSchools.CourtesySchool(rs.getLong(1),rs.getString(2),rs.getString(3)),
                PlatformSchools.search(search));
        });
    }

    public List<Section> sections(SessionPrincipal actor, long school) {
        return platform.platform(actor, () -> {
            platform.requireSupport();
            administration.lock(school, false);
            if (!administration.exists("select exists(select 1 from evaluation_runtime.institutions where id=?)", school)) {
                throw denied();
            }
            return jdbc.query("""
                select c.id,c.code,c.name from evaluation_runtime.classes c
                join evaluation_runtime.institutions i on i.id=c.institution_id
                join evaluation_runtime.periods p on p.id=c.period_id and p.institution_id=c.institution_id
                cross join (select statement_timestamp() at) t
                where c.institution_id=? and %s order by c.name,c.id
                """.formatted(EvaluationRuntime.CLASS), (rs,n) -> new Section(rs.getLong(1),rs.getString(2),rs.getString(3)), school);
        });
    }

    public PlatformSchools.Issued create(SessionPrincipal actor, long school, Create command) {
        return locked(actor, school, command.operationId(), () -> {
            if (command.role() != MemberRole.ADMIN_INSTITUCION) requireAcademicRole(command.role());
            String reason = label(command.reason(), 500);
            String fingerprint = digest(command.username(), command.displayName(), command.email(),
                    command.role(), command.sectionId(), reason);
            if (replayed(actor, school, 0, "CREATE", command.operationId(), fingerprint)) {
                return platform.readSupportDelivery(actor, command.operationId(), true);
            }
            requireAccess(school);
            if (command.role() == MemberRole.ADMIN_INSTITUCION && !administration.exists(
                    "select exists(select 1 from administration_runtime.principals where institution_id=?)", school)) {
                throw conflict("Designa primero al administrador principal.");
            }
            String password = platform.temporary("support", actor, school, command.operationId());
            var receipt = administration.provision(actor, school, 0, command.role(), new AccountCommand(
                    command.operationId(), command.username(), command.displayName(), command.email(), password));
            assign(actor, school, receipt.membershipId(), Set.of(command.role()), command.sectionId());
            receipt(actor, school, receipt.membershipId(), "CREATE", command.operationId(), fingerprint, reason);
            return new PlatformSchools.Issued(school, receipt.username(), password);
        });
    }

    public void edit(SessionPrincipal actor, long school, long member, Edit command) {
        locked(actor, school, command.operationId(), () -> {
            String name = label(command.displayName(), 200);
            String reason = label(command.reason(), 500);
            var requested = command.roles() == null ? null : command.roles().stream().sorted().toList();
            String fingerprint = digest(name, requested, command.sectionId(), reason);
            if (replayed(actor, school, member, "EDIT", command.operationId(), fingerprint)) return null;
            Membership membership = current(school, member);
            Set<MemberRole> existing = roles(school, member);
            if (requested != null && !existing.equals(Set.copyOf(requested))) {
                if (membership.protectedAdministrator() || !membership.active() || !membership.accountActive()) throw denied();
                var existingRoles = existing;
                requested.stream().filter(role -> !existingRoles.contains(role)).forEach(PlatformUserSupport::requireAcademicRole);
                requireAccess(school);
                for (MemberRole role : existing) {
                    if (!requested.contains(role)) administration.revokeGrantedRole(actor, school, member, role);
                }
                for (MemberRole role : requested) {
                    if (!existing.contains(role)) administration.grantRole(actor, school, member, role);
                }
                existing = Set.copyOf(requested);
            }
            if (command.sectionId() != null) requireAccess(school);
            assign(actor, school, member, existing, command.sectionId());
            jdbc.update("""
                insert into administration_runtime.member_names(membership_id,institution_id,display_name) values(?,?,?)
                on conflict(membership_id) do update set display_name=excluded.display_name
                """, member, school, name);
            receipt(actor, school, member, "EDIT", command.operationId(), fingerprint, reason);
            return null;
        });
    }

    public void state(SessionPrincipal actor, long school, long member, State command) {
        locked(actor, school, command.operationId(), () -> {
            if (!command.confirmed()) throw invalid("Confirma el cambio de pertenencia.");
            String reason = label(command.reason(), 500);
            String action = command.active() ? "RESUME" : "SUSPEND";
            String fingerprint = digest(reason);
            if (replayed(actor, school, member, action, command.operationId(), fingerprint)) return null;
            Membership membership = current(school, member);
            if (membership.protectedAdministrator()) throw conflict("Usa la designación de principal desde la ficha del colegio.");
            administration.changeMembershipState(actor, school, member, command.active() ? MemberState.RESUME : MemberState.SUSPEND);
            receipt(actor, school, member, action, command.operationId(), fingerprint, reason);
            return null;
        });
    }

    private <T> T locked(SessionPrincipal actor, long school, UUID operation, Supplier<T> work) {
        return platform.platform(actor, () -> {
            platform.requireSupport();
            administration.lock(school, true);
            if (!administration.exists("select exists(select 1 from evaluation_runtime.institutions where id=?)", school)) {
                throw denied();
            }
            platform.operationLock("support", operation);
            return work.get();
        });
    }

    private Membership current(long school, long member) {
        return jdbc.query("""
            select m.active,u.active,
              exists(select 1 from administration_runtime.principals p where p.institution_id=m.institution_id
                and p.membership_id=m.id)
              or exists(select 1 %s and role='ADMIN_INSTITUCION')
            from evaluation_runtime.memberships m join user_accounts u on u.id=m.account_id
            where m.institution_id=? and m.id=? and u.role<>'ADMINISTRADOR' and m.valid_from<=statement_timestamp()
              and not exists(select 1 from administration_runtime.platform_authority a where a.account_id=u.id)
              and (m.valid_until is null or m.valid_until>statement_timestamp())
            """.formatted(CURRENT_GRANT), (rs,n) -> new Membership(rs.getBoolean(1),rs.getBoolean(2),rs.getBoolean(3)),
            member, school, school, member).stream().findFirst().orElseThrow(InstitutionalAdministration::denied);
    }

    private Set<MemberRole> roles(long school, long member) {
        var roles = EnumSet.noneOf(MemberRole.class);
        roles.addAll(jdbc.query("select role " + CURRENT_GRANT,
                (rs,n) -> MemberRole.valueOf(rs.getString(1)), member, school));
        return roles;
    }

    private void requireAccess(long school) {
        if (!administration.exists("select exists(select 1 from evaluation_runtime.institutions where id=? and active)", school)
                || subscriptions.blocked(school)) {
            throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "El colegio necesita acceso institucional vigente.");
        }
    }

    private void assign(SessionPrincipal actor, long school, long member, Set<MemberRole> roles, Long section) {
        if (section == null) return;
        boolean student = roles.contains(MemberRole.ESTUDIANTE);
        boolean teacher = roles.contains(MemberRole.DOCENTE);
        if (student == teacher) throw invalid("Selecciona una única función académica para asignar una sección.");
        Instant until = jdbc.query("""
            select p.valid_until from evaluation_runtime.classes c
            join evaluation_runtime.periods p on p.id=c.period_id and p.institution_id=c.institution_id
            where c.id=? and c.institution_id=?
            """, (rs,n) -> rs.getObject(1, OffsetDateTime.class).toInstant(), section, school)
                .stream().findFirst().orElseThrow(InstitutionalAdministration::denied);
        administration.insertEpisode(actor, school, new NewEpisode(section, member, until),
                teacher ? Teaching.RESPONSABLE : null);
    }

    private static void requireAcademicRole(MemberRole role) {
        if (role != MemberRole.DOCENTE && role != MemberRole.ESTUDIANTE) throw denied();
    }

    private String digest(Object... values) {
        return runtime.digest(runtime.encode(Arrays.asList(values)));
    }

    private boolean replayed(SessionPrincipal actor, long school, long member, String action, UUID operation, String digest) {
        return !jdbc.query("""
            select institution_id,membership_id,actor_id,action,request_hash
            from administration_runtime.support_operations where operation_id=?
            """, (rs,n) -> {
                if (rs.getLong(1) != school || (member != 0 && rs.getLong(2) != member) || rs.getLong(3) != actor.userId()
                        || !action.equals(rs.getString(4)) || !digest.equals(rs.getString(5))) {
                    throw PlatformSchools.changedOperation();
                }
                return true;
            }, operation).isEmpty();
    }

    private void receipt(SessionPrincipal actor, long school, long member, String action, UUID operation, String digest, String reason) {
        jdbc.update("""
            insert into administration_runtime.support_operations
              (operation_id,institution_id,membership_id,actor_id,action,request_hash,reason) values(?,?,?,?,?,?,?)
            """, operation, school, member, actor.userId(), action, digest, reason);
        administration.evidence(actor, school, "PLATFORM_USER_" + action, "InstitutionMembership", member, member);
    }
}
