package com.morales.chemicallab.controller;

import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.service.PlatformSchools;
import com.morales.chemicallab.service.PlatformSchools.*;
import com.morales.chemicallab.service.PlatformUserSupport;
import com.morales.chemicallab.service.InstitutionalAdministration.Page;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/platform")
class PlatformSchoolsController {
    private static final String SCHOOLS = "/schools/v1";
    private final PlatformSchools schools;
    private final PlatformUserSupport support;
    private static final String SUPPORT = "/users/v1/support";

    @GetMapping(SUPPORT)
    ResponseEntity<PlatformUserSupport.Availability> supportAvailable(@AuthenticationPrincipal SessionPrincipal actor) {
        return fresh(support.availability(actor));
    }

    @GetMapping(SUPPORT + "/schools")
    ResponseEntity<java.util.List<CourtesySchool>> supportSchools(@AuthenticationPrincipal SessionPrincipal actor,
            @RequestParam(defaultValue="") String search) {
        return fresh(support.schools(actor, search));
    }

    @GetMapping(SUPPORT + "/schools/{school}/sections")
    ResponseEntity<java.util.List<PlatformUserSupport.Section>> supportSections(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long school) {
        return fresh(support.sections(actor, school));
    }

    @PostMapping(SUPPORT + "/schools/{school}/members")
    ResponseEntity<Issued> createMember(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @Valid @RequestBody PlatformUserSupport.Create command) {
        return fresh(support.create(actor, school, command));
    }

    @PatchMapping(SUPPORT + "/schools/{school}/members/{member}")
    ResponseEntity<Void> editMember(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @PathVariable long member, @Valid @RequestBody PlatformUserSupport.Edit command) {
        support.edit(actor, school, member, command);
        return done();
    }

    @PatchMapping(SUPPORT + "/schools/{school}/members/{member}/state")
    ResponseEntity<Void> memberState(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @PathVariable long member, @Valid @RequestBody PlatformUserSupport.State command) {
        support.state(actor, school, member, command);
        return done();
    }

    @GetMapping(SCHOOLS)
    ResponseEntity<Page> schools(@AuthenticationPrincipal SessionPrincipal actor,
            @RequestParam(defaultValue="") String search, @RequestParam(defaultValue="0") long after,
            @RequestParam(defaultValue="20") int limit, @RequestParam(defaultValue="false") boolean verified) {
        return fresh(schools.schools(actor,search,verified,after,limit));
    }

    @GetMapping("/users/v1")
    ResponseEntity<Page> users(@AuthenticationPrincipal SessionPrincipal actor, @RequestParam(defaultValue="") String search,
            @RequestParam(defaultValue="") String school, @RequestParam(defaultValue="0") long after,
            @RequestParam(defaultValue="20") int limit) {
        return fresh(schools.users(actor,search,school,after,limit));
    }

    @GetMapping(SCHOOLS + "/courtesy-options")
    ResponseEntity<java.util.List<CourtesySchool>> courtesySchools(@AuthenticationPrincipal SessionPrincipal actor,
            @RequestParam(defaultValue="") String search) {
        return fresh(schools.courtesySchools(actor,search));
    }

    @PostMapping("/users/v1/{membership}/recovery")
    ResponseEntity<Issued> recoverUser(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long membership,
            @Valid @RequestBody Recovery command) {
        return fresh(schools.recoverUser(actor,membership,command));
    }

    @GetMapping(SCHOOLS + "/{school}")
    ResponseEntity<Detail> detail(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school) {
        return fresh(schools.detail(actor,school));
    }

    @PostMapping(value=SCHOOLS, consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Issued> register(@AuthenticationPrincipal SessionPrincipal actor, @Valid @RequestPart Registration command,
            @RequestPart(required=false) MultipartFile attachment) {
        return fresh(schools.register(actor,command,attachment));
    }

    @PostMapping(SCHOOLS + "/credential-delivery")
    ResponseEntity<Issued> delivery(@AuthenticationPrincipal SessionPrincipal actor, @Valid @RequestBody Delivery command) {
        return fresh(schools.delivery(actor,command));
    }

    @PostMapping(SCHOOLS + "/credential-delivery/status")
    ResponseEntity<Void> deliveryStatus(@AuthenticationPrincipal SessionPrincipal actor, @Valid @RequestBody Delivery command) {
        schools.deliveryStatus(actor,command);
        return done();
    }

    @PatchMapping(SCHOOLS + "/{school}")
    ResponseEntity<Void> rename(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @Valid @RequestBody Rename command) {
        schools.rename(actor,school,command);
        return done();
    }

    @PutMapping(SCHOOLS + "/{school}/principal")
    ResponseEntity<Void> designate(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @RequestBody Designation command) {
        schools.designate(actor,school,command);
        return done();
    }

    @PostMapping(SCHOOLS + "/{school}/verification")
    ResponseEntity<Void> verify(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @Valid @RequestBody Verification command) {
        schools.verify(actor,school,command);
        return done();
    }

    @PostMapping(SCHOOLS + "/{school}/principal/recovery")
    ResponseEntity<Issued> recover(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @Valid @RequestBody Recovery command) {
        return fresh(schools.recover(actor,school,command));
    }

    @PostMapping(value=SCHOOLS + "/{school}/documents", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Document> upload(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @RequestParam UUID operationId, @RequestPart MultipartFile attachment) {
        return fresh(schools.upload(actor,school,operationId,attachment));
    }

    @GetMapping(SCHOOLS + "/{school}/documents/{document}")
    ResponseEntity<byte[]> download(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long school,
            @PathVariable UUID document) {
        var file=schools.download(actor,school,document);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.filename(), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options","nosniff").body(file.data());
    }

    private static <T> ResponseEntity<T> fresh(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }

    private static ResponseEntity<Void> done() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
