package com.morales.chemicallab.controller;

import com.morales.chemicallab.dto.NewEvaluationExecution.*;
import com.morales.chemicallab.dto.AttemptEventSummaryResponse;
import com.morales.chemicallab.dto.InstitutionalAttemptReview;
import com.morales.chemicallab.dto.InstitutionalAttemptTrace;
import com.morales.chemicallab.dto.RegisterAttemptEventRequest;
import com.morales.chemicallab.entity.AttemptEventType;
import com.morales.chemicallab.security.SessionPrincipal;
import com.morales.chemicallab.service.InstitutionalAttemptEventService;
import com.morales.chemicallab.service.NewEvaluationExecutionService;
import jakarta.validation.Valid;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.util.*;

/** Versioned namespace: every attempt ID here selects ONLY NEW_V1 persistent execution. */
@RestController
@RequestMapping("/api/institutions/{institutionId}/classes/{classId}/evaluation-execution/NEW/v1/evaluations/{evaluationId}/deliveries/{deliveryId}/revisions/{revisionId}")
public class NewEvaluationExecutionController {
    private final NewEvaluationExecutionService service;
    private final InstitutionalAttemptEventService events;
    public NewEvaluationExecutionController(NewEvaluationExecutionService service,InstitutionalAttemptEventService events){this.service=service;this.events=events;}
    private InstitutionalAttemptEventService.Scope scope(Map<String,String> ids,long attemptId){
        return new InstitutionalAttemptEventService.Scope(id(ids,"institutionId"),id(ids,"classId"),id(ids,"evaluationId"),id(ids,"deliveryId"),id(ids,"revisionId"),attemptId);
    }
    /** Registra el hito del intento solo después de que la operación académica quedó confirmada. */
    private ResponseEntity<Receipt> milestone(SessionPrincipal actor,Map<String,String> ids,ResponseEntity<Receipt> response,AttemptEventType type){
        Receipt receipt=response.getBody();
        if(receipt!=null)events.lifecycle(actor,scope(ids,receipt.attemptId()),type,type==AttemptEventType.ATTEMPT_STARTED?receipt.startedAt():receipt.submittedAt());
        return response;
    }
    private long id(Map<String,String> ids,String name){return Long.parseLong(ids.get(name));}
    private Long attempt(Map<String,String> ids){return ids.containsKey("attemptId")?id(ids,"attemptId"):null;}
    private ResponseEntity<Object> read(SessionPrincipal actor,Map<String,String> ids,String projection,Long recipient) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.read(actor,id(ids,"institutionId"),id(ids,"classId"),id(ids,"evaluationId"),id(ids,"deliveryId"),id(ids,"revisionId"),attempt(ids),projection,recipient));
    }
    private ResponseEntity<Receipt> write(SessionPrincipal actor,Map<String,String> ids,String operation,Long child,UUID key,Answer answer,List<Answer> answers,Integer score,BigDecimal amount,String text) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.write(actor,id(ids,"institutionId"),id(ids,"classId"),id(ids,"evaluationId"),id(ids,"deliveryId"),id(ids,"revisionId"),attempt(ids),operation,child,key,answer,answers,score,amount,text));
    }
    @GetMapping
    public ResponseEntity<Object> delivery(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@RequestParam(required=false) Long recipientAccountId){return read(actor,ids,"delivery",recipientAccountId);}
    @GetMapping("/own-attempts/{attemptId}")
    public ResponseEntity<Object> own(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids){return read(actor,ids,"own",null);}
    @GetMapping("/own-attempts/{attemptId}/correction")
    public ResponseEntity<Object> correction(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids){return read(actor,ids,"correction",null);}
    @GetMapping("/attempts/{attemptId}/review")
    public ResponseEntity<Object> review(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids){return read(actor,ids,"review",null);}
    @PostMapping("/own-attempts")
    public ResponseEntity<Receipt> start(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody Command body){return milestone(actor,ids,write(actor,ids,"START",null,body.operationId(),null,null,null,null,null),AttemptEventType.ATTEMPT_STARTED);}
    @PostMapping("/own-attempts/{attemptId}/answers")
    public ResponseEntity<Receipt> save(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody Save body){return write(actor,ids,"SAVE",null,body.operationId(),body.answer(),null,null,null,null);}
    @PostMapping("/own-attempts/{attemptId}/submit")
    public ResponseEntity<Receipt> submit(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody Submit body){return milestone(actor,ids,write(actor,ids,"SUBMIT",null,body.operationId(),null,body.answers(),null,null,null),AttemptEventType.ATTEMPT_SUBMITTED);}
    /** Sale del intento: lo envía con las respuestas ya guardadas, aunque falten abiertas obligatorias. */
    @PostMapping("/own-attempts/{attemptId}/exit")
    public ResponseEntity<Receipt> exit(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody Command body){return milestone(actor,ids,write(actor,ids,"EXIT",null,body.operationId(),null,null,null,null,null),AttemptEventType.ATTEMPT_EXITED);}
    /** Incidencia del intento propio en curso (foco, intento de salida o herramienta permitida). */
    @PostMapping("/own-attempts/{attemptId}/events")
    public ResponseEntity<AttemptEventSummaryResponse> event(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody RegisterAttemptEventRequest body){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(events.record(actor,scope(ids,id(ids,"attemptId")),body));
    }
    /** Trazabilidad del intento para el docente que puede revisarlo. */
    @GetMapping("/attempts/{attemptId}/events")
    public ResponseEntity<InstitutionalAttemptTrace.Trace> trace(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(events.trace(actor,scope(ids,id(ids,"attemptId")),page,size));
    }
    @PostMapping("/attempts/{attemptId}/review/answers/{answerId}")
    public ResponseEntity<Receipt> grade(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody InstitutionalAttemptReview.Grade body){return write(actor,ids,"GRADE",id(ids,"answerId"),body.operationId(),null,null,body.score(),null,body.feedback());}
    @PostMapping("/attempts/{attemptId}/review/complete")
    public ResponseEntity<Receipt> complete(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody Command body){return write(actor,ids,"COMPLETE",null,body.operationId(),null,null,null,null,null);}
    @PostMapping("/attempts/{attemptId}/review/adjustments")
    public ResponseEntity<Receipt> add(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody InstitutionalAttemptReview.Adjustment body){return write(actor,ids,"ADD",null,body.operationId(),null,null,null,body.amount(),body.reason());}
    @PostMapping("/attempts/{attemptId}/review/adjustments/{adjustmentId}/void")
    public ResponseEntity<Receipt> remove(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody Command body){return write(actor,ids,"REMOVE",id(ids,"adjustmentId"),body.operationId(),null,null,null,null,null);}
    @PostMapping("/attempts/{attemptId}/review/feedback")
    public ResponseEntity<Receipt> feedback(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody InstitutionalAttemptReview.Feedback body){return write(actor,ids,"FEEDBACK",null,body.operationId(),null,null,null,null,body.overallFeedback());}
    @PostMapping("/attempts/{attemptId}/review/close")
    public ResponseEntity<Receipt> close(@AuthenticationPrincipal SessionPrincipal actor,@PathVariable Map<String,String> ids,@Valid @RequestBody Command body){return write(actor,ids,"CLOSE",null,body.operationId(),null,null,null,null,null);}
}
