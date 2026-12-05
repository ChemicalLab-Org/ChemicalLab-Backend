package com.morales.chemicallab.controller;

import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.service.InstitutionalAdministration;
import com.morales.chemicallab.service.InstitutionalAdministration.*;
import com.morales.chemicallab.service.InstitutionalEvaluationCatalog;
import com.morales.chemicallab.service.InstitutionalSupervision;
import com.morales.chemicallab.service.AdministrationRuntimeContract;
import com.morales.chemicallab.service.InstitutionalSupervision.Section;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.List;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api")
public class InstitutionalAdministrationController {
    private static final String SCOPES = "/institution-administration/v1";
    private static final String PLATFORM = "/platform/institutions/v1";
    private static final String INSTITUTION = "/institutions/{institution}/administration/v1";
    private final InstitutionalAdministration admin;
    private final InstitutionalSupervision supervision;
    private final AdministrationRuntimeContract contract;

    public record Id(long id) {}
    public record InstitutionName(String name, UUID operationId) {}
    public record Status(@NotNull Boolean active) {}

    @GetMapping(SCOPES + "/access")
    public ResponseEntity<Access> access(@AuthenticationPrincipal SessionPrincipal actor) {
        return fresh(admin.access(actor));
    }

    @GetMapping(SCOPES + "/roles")
    public ResponseEntity<Roles> roles(@AuthenticationPrincipal SessionPrincipal actor) {
        return fresh(admin.roles(actor));
    }

    @PostMapping(INSTITUTION + "/teachers")
    public ResponseEntity<AccountReceipt> teacher(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @Valid @RequestBody AccountCommand command) {
        return fresh(admin.createTeacher(actor, institution, command));
    }

    @GetMapping(INSTITUTION + "/permissions")
    public ResponseEntity<Permissions> permissions(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution) {
        return fresh(admin.permissions(actor,institution));
    }

    @PostMapping(INSTITUTION + "/students")
    public ResponseEntity<AccountReceipt> schoolStudent(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @Valid @RequestBody AccountCommand command) {
        return fresh(admin.createSchoolStudent(actor,institution,command));
    }

    @PostMapping(INSTITUTION + "/deliveries/{creation}/temporary-password")
    public ResponseEntity<AccountReceipt> recoverSchoolDelivery(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @PathVariable UUID creation, @Valid @RequestBody AccountCommand command) {
        return fresh(admin.recoverSchoolDelivery(actor, institution, creation, command));
    }

    @PostMapping(INSTITUTION + "/members/{member}/temporary-password")
    public ResponseEntity<AccountReceipt> resetSchoolMember(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution,@PathVariable long member,@Valid @RequestBody AccountCommand command) {
        return fresh(admin.resetSchoolMember(actor,institution,member,command));
    }

    @GetMapping("/institutions/{institution}/classes/{clazz}/roster/v1")
    public ResponseEntity<RosterSummary> roster(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @PathVariable long clazz) {
        return fresh(admin.rosterSummary(actor, institution, clazz));
    }

    @GetMapping("/institutions/{institution}/classes/{clazz}/roster/v1/students")
    public ResponseEntity<InstitutionalEvaluationCatalog.Page<RosterStudent>> rosterStudents(
            @AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution, @PathVariable long clazz,
            @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "20") int limit) {
        return fresh(admin.rosterStudents(actor, institution, clazz, after, limit));
    }

    @PostMapping("/institutions/{institution}/classes/{clazz}/roster/v1/students")
    public ResponseEntity<AccountReceipt> student(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @PathVariable long clazz, @Valid @RequestBody AccountCommand command) {
        return fresh(admin.createStudent(actor, institution, clazz, command));
    }

    public record UsernameCheck(String username) {}

    @PostMapping("/institutions/{institution}/classes/{clazz}/roster/v1/username-availability")
    public ResponseEntity<UsernameAvailability> rosterUsername(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @PathVariable long clazz, @RequestBody UsernameCheck check) {
        return fresh(admin.rosterUsername(actor, institution, clazz, check.username()));
    }

    @PostMapping("/institutions/{institution}/classes/{clazz}/roster/v1/students/{enrollment}/temporary-password")
    public ResponseEntity<AccountReceipt> resetRosterStudent(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @PathVariable long clazz, @PathVariable long enrollment,
            @Valid @RequestBody AccountCommand command) {
        return fresh(admin.resetRosterStudent(actor, institution, clazz, enrollment, command));
    }

    @GetMapping(SCOPES + "/institutions")
    public ResponseEntity<Page> institutions(@AuthenticationPrincipal SessionPrincipal actor,
            @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "20") int limit) {
        return fresh(admin.institutions(actor, false, after, limit));
    }

    @GetMapping(PLATFORM)
    public ResponseEntity<Page> platformInstitutions(@AuthenticationPrincipal SessionPrincipal actor,
            @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "20") int limit) {
        return fresh(admin.institutions(actor, true, after, limit));
    }

    @PostMapping(PLATFORM)
    public ResponseEntity<Id> create(@AuthenticationPrincipal SessionPrincipal actor, @RequestBody InstitutionName body) {
        admin.requirePlatform(actor);
        if (contract.coordinated()) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT, "Crea el colegio junto con su administrador principal.");
        return fresh(new Id(admin.createInstitution(actor, body.name(), body.operationId())));
    }

    @PatchMapping(PLATFORM + "/{institution}/state")
    public ResponseEntity<Void> state(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @Valid @RequestBody Status body) {
        admin.institutionState(actor, institution, body.active());
        return noContent();
    }

    @GetMapping(PLATFORM + "/{institution}/representation")
    public ResponseEntity<List<Representation>> representation(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution) {
        return fresh(admin.representation(actor, institution));
    }

    @PostMapping(PLATFORM + "/{institution}/first-administrator/issue")
    public ResponseEntity<AccountReceipt> issueFirstAdmin(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @Valid @RequestBody AccountCommand command) {
        return fresh(admin.issueFirstAdmin(actor, institution, command));
    }

    @PostMapping(PLATFORM + "/{institution}/first-administrator")
    public ResponseEntity<CreatedMember> firstAdmin(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @RequestBody NewAccount body) {
        return fresh(admin.firstAdmin(actor, institution, body));
    }

    @GetMapping(INSTITUTION + "/records/{section}")
    public ResponseEntity<Page> records(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable Section section, @RequestParam(defaultValue = "EVALUATIONS") Library library,
            @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "20") int limit) {
        return fresh(supervision.list(actor, institution, section, library, after, limit));
    }

    @GetMapping(INSTITUTION + "/eligible-members")
    public ResponseEntity<Page> eligibleMembers(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestParam String role, @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "20") int limit) {
        return fresh(supervision.eligibleMembers(actor, institution, role, after, limit));
    }

    @GetMapping(INSTITUTION + "/school-status")
    public ResponseEntity<SchoolStatus> schoolStatus(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution) {
        return fresh(admin.schoolStatus(actor, institution));
    }

    @GetMapping(INSTITUTION + "/users")
    public ResponseEntity<Page> users(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestParam(defaultValue = "") String role, @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "20") int limit) {
        return fresh(supervision.users(actor, institution, role, mine, after, limit));
    }

    @PatchMapping(INSTITUTION + "/members/{member}")
    public ResponseEntity<Void> rename(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long member, @RequestBody Rename request) {
        admin.rename(actor, institution, member, request);
        return ResponseEntity.noContent().build();
    }

    @GetMapping(INSTITUTION + "/summary")
    public ResponseEntity<Map<String,Object>> summary(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution) {
        return fresh(supervision.summary(actor, institution));
    }

    @GetMapping(INSTITUTION + "/activity")
    public ResponseEntity<Page> activity(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestParam(required = false) Long member, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "20") int limit) {
        return fresh(supervision.events(actor, institution, false, member, before, limit));
    }

    @GetMapping(INSTITUTION + "/audit")
    public ResponseEntity<Page> audit(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestParam(required = false) Long member, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "20") int limit) {
        return fresh(supervision.events(actor, institution, true, member, before, limit));
    }

    @PostMapping(INSTITUTION + "/members")
    public ResponseEntity<CreatedMember> member(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestBody NewAccount body) {
        return fresh(admin.member(actor, institution, body));
    }

    @PatchMapping(INSTITUTION + "/members/{member}/state/{state}")
    public ResponseEntity<Void> memberState(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long member, @PathVariable MemberState state) {
        admin.membershipState(actor, institution, member, state);
        return noContent();
    }

    @PutMapping(INSTITUTION + "/members/{member}/roles/{role}")
    public ResponseEntity<Id> role(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long member, @PathVariable MemberRole role) {
        return fresh(new Id(admin.role(actor, institution, member, role)));
    }

    @DeleteMapping(INSTITUTION + "/members/{member}/roles/{role}")
    public ResponseEntity<Void> revokeRole(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long member, @PathVariable MemberRole role) {
        admin.revokeRole(actor, institution, member, role);
        return noContent();
    }

    @PostMapping(INSTITUTION + "/periods")
    public ResponseEntity<Id> period(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestBody NewPeriod body) {
        return fresh(new Id(admin.period(actor, institution, body)));
    }

    @PostMapping(INSTITUTION + "/classes")
    public ResponseEntity<Id> clazz(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestBody NewClass body) {
        return fresh(new Id(admin.createClass(actor, institution, body)));
    }

    @PatchMapping(INSTITUTION + "/periods/{id}/close")
    public ResponseEntity<Void> closePeriod(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long id) {
        admin.close(actor, institution, id, true);
        return noContent();
    }

    @PatchMapping(INSTITUTION + "/classes/{id}/close")
    public ResponseEntity<Void> closeClass(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long id) {
        admin.close(actor, institution, id, false);
        return noContent();
    }

    @PostMapping(INSTITUTION + "/enrollments")
    public ResponseEntity<Id> enroll(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestBody NewEpisode body) {
        return fresh(new Id(admin.episode(actor, institution, body, null)));
    }

    @PostMapping(INSTITUTION + "/teaching")
    public ResponseEntity<Id> teach(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @RequestBody NewTeaching body) {
        if (body.faculty() == null) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Selecciona la función docente.");
        return fresh(new Id(admin.episode(actor, institution,
                new NewEpisode(body.classId(), body.membershipId(), body.until()), body.faculty())));
    }

    @PatchMapping(INSTITUTION + "/enrollments/{id}/end")
    public ResponseEntity<Void> endEnrollment(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long id) {
        admin.endEpisode(actor, institution, id, false);
        return noContent();
    }

    @PatchMapping(INSTITUTION + "/teaching/{id}/end")
    public ResponseEntity<Void> endTeaching(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long id) {
        admin.endEpisode(actor, institution, id, true);
        return noContent();
    }

    @PostMapping(INSTITUTION + "/library/{library}/faculties")
    public ResponseEntity<Id> faculty(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable Library library, @RequestBody NewFaculty body) {
        if (body.faculty() == null) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Selecciona la facultad de biblioteca.");
        return fresh(new Id(admin.faculty(actor, institution, library, body)));
    }

    @DeleteMapping(INSTITUTION + "/library/{library}/faculties/{id}")
    public ResponseEntity<Void> revokeFaculty(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable Library library, @PathVariable long id) {
        admin.revokeFaculty(actor, institution, library, id);
        return noContent();
    }

    private static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static <T> ResponseEntity<T> fresh(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
