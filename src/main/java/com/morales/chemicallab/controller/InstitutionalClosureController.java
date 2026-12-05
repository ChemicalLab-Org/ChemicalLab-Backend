package com.morales.chemicallab.controller;

import com.morales.chemicallab.dto.InstitutionalContent;
import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.service.EvaluationRuntimeClosures;
import com.morales.chemicallab.service.EvaluationRuntimeClosures.Receipt;
import com.morales.chemicallab.service.InstitutionalContentService;
import com.morales.chemicallab.service.InstitutionalEvaluationCatalog.Page;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** Archivado y retiro de asignaciones del panel docente, siempre dentro del colegio y la sección de la ruta. */
@RestController
@RequestMapping("/api/institutions/{institution}/classes/{clazz}")
public class InstitutionalClosureController {
    private final EvaluationRuntimeClosures evaluations;
    private final InstitutionalContentService contents;

    public InstitutionalClosureController(EvaluationRuntimeClosures evaluations, InstitutionalContentService contents) {
        this.evaluations = evaluations;
        this.contents = contents;
    }

    @PostMapping(value = "/evaluation-authoring/NEW/v1/evaluations/{evaluation}/archive", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Receipt> archiveEvaluation(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long clazz, @PathVariable long evaluation, @RequestBody byte[] body) {
        return noStore(evaluations.archive(actor, institution, clazz, evaluation, body));
    }

    @PostMapping(value = "/evaluation-assignments/NEW/v1/evaluations/{evaluation}/revisions/{revision}/deliveries/{delivery}/withdraw",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Receipt> withdrawEvaluation(@AuthenticationPrincipal SessionPrincipal actor, @PathVariable long institution,
            @PathVariable long clazz, @PathVariable long evaluation, @PathVariable long revision, @PathVariable long delivery,
            @RequestBody byte[] body) {
        return noStore(evaluations.withdraw(actor, institution, clazz, evaluation, revision, delivery, body));
    }

    @GetMapping("/contents/NEW/v1/deliveries")
    public ResponseEntity<Page<InstitutionalContent.ClassDelivery>> contentDeliveries(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @PathVariable long clazz, @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "25") int limit) {
        return noStore(contents.classDeliveries(actor, new InstitutionalContent.Scope(institution, clazz), after, limit));
    }

    @PostMapping(value = "/contents/NEW/v1/library/{content}/archive", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<InstitutionalContent.Closure> archiveContent(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @PathVariable long clazz, @PathVariable long content,
            @RequestBody InstitutionalContent.Command command) {
        return noStore(contents.archive(actor, new InstitutionalContent.Scope(institution, clazz), content, command));
    }

    @PostMapping(value = "/contents/NEW/v1/deliveries/{delivery}/withdraw", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<InstitutionalContent.Closure> withdrawContent(@AuthenticationPrincipal SessionPrincipal actor,
            @PathVariable long institution, @PathVariable long clazz, @PathVariable long delivery,
            @RequestBody InstitutionalContent.Command command) {
        return noStore(contents.withdraw(actor, new InstitutionalContent.Scope(institution, clazz), delivery, command));
    }

    private static <T> ResponseEntity<T> noStore(T payload) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payload);
    }
}
