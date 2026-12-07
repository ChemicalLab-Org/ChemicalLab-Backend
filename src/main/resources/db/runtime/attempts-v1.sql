-- Permite cambiar el límite de intentos de una evaluación institucional ya creada.
-- Repetible: solo reemplaza la función del disparador runtime_academic. No crea, modifica ni borra tablas ni filas, y
-- no bloquea a quienes estén usando la aplicación. El backend anterior funciona igual con esta función instalada.
-- Se aplica después de evaluation-v1.sql. Todo lo demás es idéntico a esa versión: los intentos, notas, entregas y
-- revisiones publicadas siguen siendo inmutables, y el límite nunca baja de los intentos ya usados por una estudiante.
-- Para deshacerlo, vuelve a ejecutar la definición de guard_academic de evaluation-v1.sql con CREATE OR REPLACE.
BEGIN;
DO $guard$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM evaluation_runtime.contract WHERE version=1) THEN
    RAISE EXCEPTION 'Evaluation runtime contract v1 required';
  END IF;
END $guard$;

CREATE OR REPLACE FUNCTION evaluation_runtime.guard_academic() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE op evaluation_runtime.operations%ROWTYPE; expected text; root bigint;
BEGIN
  IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Immutable academic history'; END IF;
  SELECT * INTO STRICT op FROM evaluation_runtime.operations
    WHERE operation_id=nullif(current_setting('evaluation_runtime.operation',true),'')::uuid
      AND result IS NULL AND xmin=pg_current_xact_id()::text::xid;
  root := CASE WHEN TG_TABLE_NAME='resources' THEN NEW.id ELSE (to_jsonb(NEW)->>'resource_id')::bigint END;
  IF op.institution_id<>NEW.institution_id OR (op.evaluation_id IS DISTINCT FROM root AND op.action<>'CREATE_NEW_AUTHORING') THEN
    RAISE EXCEPTION 'Command scope mismatch';
  END IF;
  IF TG_TABLE_NAME='resources' AND TG_OP='UPDATE' THEN
    -- Único cambio admitido en una evaluación existente: su límite de intentos, dentro de un comando de autoría.
    IF op.action NOT IN ('ATTEMPTS_NEW_AUTHORING','EDIT_NEW_AUTHORING','SUCCESSOR_NEW_AUTHORING')
        OR (to_jsonb(OLD)-'max_attempts') IS DISTINCT FROM (to_jsonb(NEW)-'max_attempts') THEN
      RAISE EXCEPTION 'Immutable evaluation identity';
    END IF;
    IF NEW.max_attempts<(SELECT coalesce(max(used),0) FROM (
        SELECT count(*) used FROM evaluation_runtime.attempts WHERE resource_id=root GROUP BY account_id) ledger) THEN
      RAISE EXCEPTION 'F09 attempt budget below attempts already used';
    END IF;
  ELSIF TG_TABLE_NAME='resources' THEN
    IF TG_OP<>'INSERT' OR op.action<>'CREATE_NEW_AUTHORING' OR NEW.origin_class_id<>op.class_id
        OR NEW.author_account_id<>op.actor_id THEN RAISE EXCEPTION 'Native creation required'; END IF;
  ELSIF TG_TABLE_NAME='revisions' THEN
    IF TG_OP='INSERT' THEN
      IF NEW.status<>'DRAFT' OR op.action NOT IN ('CREATE_NEW_AUTHORING','SUCCESSOR_NEW_AUTHORING') THEN
        RAISE EXCEPTION 'Draft creation required';
      END IF;
    ELSIF OLD.status='PUBLISHED' OR
      (to_jsonb(OLD)-ARRAY['payload','payload_checksum','status','version','published_at']) IS DISTINCT FROM
      (to_jsonb(NEW)-ARRAY['payload','payload_checksum','status','version','published_at'])
      OR NEW.version<>OLD.version+1 THEN
      RAISE EXCEPTION 'Published revision or immutable identity';
    ELSIF NOT ((op.action='EDIT_NEW_AUTHORING' AND NEW.status='DRAFT') OR
       (op.action='PUBLISH_NEW_AUTHORING' AND NEW.status='PUBLISHED' AND NEW.payload=OLD.payload)) THEN
      RAISE EXCEPTION 'Revision command mismatch';
    END IF;
  ELSIF TG_TABLE_NAME IN ('deliveries','recipients') THEN
    IF TG_OP<>'INSERT' OR op.action<>'ASSIGN_NEW_DELIVERY' OR NEW.class_id<>op.class_id THEN
      RAISE EXCEPTION 'Immutable delivery or admission';
    END IF;
    IF TG_TABLE_NAME='deliveries' AND NOT EXISTS (
      SELECT 1 FROM evaluation_runtime.revisions WHERE id=NEW.revision_id AND status='PUBLISHED') THEN
      RAISE EXCEPTION 'Published revision required';
    END IF;
  ELSE
    IF NEW.class_id<>op.class_id THEN RAISE EXCEPTION 'Attempt class mismatch'; END IF;
    IF TG_OP='INSERT' THEN
      PERFORM id FROM evaluation_runtime.resources WHERE id=root FOR UPDATE;
      IF op.action<>'START_NEW_EXECUTION' OR NEW.account_id<>op.actor_id OR NEW.status<>'IN_PROGRESS'
        OR NEW.attempt_number<>(SELECT count(*)+1 FROM evaluation_runtime.attempts WHERE resource_id=root AND account_id=NEW.account_id)
        OR NEW.attempt_number>(SELECT max_attempts FROM evaluation_runtime.resources WHERE id=root) THEN
        RAISE EXCEPTION 'F09 attempt budget';
      END IF;
    ELSE
      IF OLD.grade_closed OR (to_jsonb(OLD) - ARRAY['answers','adjustments','current_question_index','status','score','max_score',
        'final_score','overall_feedback','submitted_at','graded_at','grade_closed','grade_closed_at','grade_closed_by']) IS DISTINCT FROM
        (to_jsonb(NEW) - ARRAY['answers','adjustments','current_question_index','status','score','max_score',
        'final_score','overall_feedback','submitted_at','graded_at','grade_closed','grade_closed_at','grade_closed_by']) THEN
        RAISE EXCEPTION 'Immutable attempt identity or closed grade';
      END IF;
      expected := replace(op.action,'_NEW_EXECUTION','');
      IF (expected IN ('SAVE','SUBMIT') AND (OLD.account_id<>op.actor_id OR OLD.status<>'IN_PROGRESS'))
         OR (expected IN ('GRADE','COMPLETE','ADD','REMOVE','FEEDBACK','CLOSE') AND (OLD.account_id=op.actor_id OR OLD.status='IN_PROGRESS'))
         OR expected NOT IN ('SAVE','SUBMIT','GRADE','COMPLETE','ADD','REMOVE','FEEDBACK','CLOSE')
         OR (expected='SAVE' AND (NEW.status<>OLD.status OR clock_timestamp()>=OLD.deadline))
         OR (expected NOT IN ('SUBMIT','CLOSE') AND NEW.grade_closed) THEN
        RAISE EXCEPTION 'Attempt command mismatch';
      END IF;
    END IF;
  END IF;
  RETURN NEW;
END $$;
COMMIT;
