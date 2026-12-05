-- Archivado de recursos y retiro de asignaciones del panel docente institucional.
-- Se aplica una sola vez, con los escritores detenidos, después de evaluation-v1.sql y content-v1.sql.
-- No modifica filas existentes: los cierres son hechos nuevos, auditados y de solo inserción.
-- Las entregas, destinatarios, intentos y revisiones conservan su historia; un cierre solo impide
-- nuevos inicios y oculta el recurso del catálogo del estudiante. El intento en curso mantiene su
-- plazo de servidor (T05) y la revisión del docente sigue disponible.
BEGIN;
SELECT version FROM evaluation_runtime.contract WHERE version=1;
SELECT version FROM content_runtime.contract WHERE version=1;
DO $guard$
BEGIN
  IF to_regclass('evaluation_runtime.closures') IS NOT NULL OR to_regclass('content_runtime.closures') IS NOT NULL THEN
    RAISE EXCEPTION 'Closures already installed';
  END IF;
END $guard$;

CREATE TABLE evaluation_runtime.closures(
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  kind varchar(10) NOT NULL CHECK(kind IN ('ARCHIVE','WITHDRAW')),
  resource_id bigint NOT NULL, institution_id bigint NOT NULL, class_id bigint NOT NULL,
  delivery_id bigint, revision_id bigint,
  operation_id uuid NOT NULL UNIQUE REFERENCES evaluation_runtime.operations(operation_id),
  closed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  CHECK((kind='WITHDRAW')=(delivery_id IS NOT NULL) AND (delivery_id IS NULL)=(revision_id IS NULL)),
  FOREIGN KEY(resource_id,institution_id) REFERENCES evaluation_runtime.resources(id,institution_id),
  FOREIGN KEY(class_id,institution_id) REFERENCES evaluation_runtime.classes(id,institution_id),
  FOREIGN KEY(delivery_id,resource_id,revision_id,institution_id,class_id)
    REFERENCES evaluation_runtime.deliveries(id,resource_id,revision_id,institution_id,class_id)
);
CREATE UNIQUE INDEX runtime_closure_archive ON evaluation_runtime.closures(resource_id) WHERE kind='ARCHIVE';
CREATE UNIQUE INDEX runtime_closure_withdraw ON evaluation_runtime.closures(delivery_id) WHERE kind='WITHDRAW';

CREATE FUNCTION evaluation_runtime.guard_closure() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE op evaluation_runtime.operations%ROWTYPE;
BEGIN
  IF TG_OP<>'INSERT' THEN RAISE EXCEPTION 'Retain closure history'; END IF;
  SELECT * INTO op FROM evaluation_runtime.operations
    WHERE operation_id=nullif(current_setting('evaluation_runtime.operation',true),'')::uuid
      AND result IS NULL AND xmin=pg_current_xact_id()::text::xid;
  IF NOT FOUND OR op.operation_id<>NEW.operation_id OR op.institution_id<>NEW.institution_id
     OR op.class_id<>NEW.class_id OR op.evaluation_id IS DISTINCT FROM NEW.resource_id
     OR op.action<>(CASE NEW.kind WHEN 'ARCHIVE' THEN 'ARCHIVE_NEW_AUTHORING' ELSE 'WITHDRAW_NEW_DELIVERY' END) THEN
    RAISE EXCEPTION 'Closure requires its pending command';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER runtime_closure BEFORE INSERT OR UPDATE OR DELETE ON evaluation_runtime.closures
  FOR EACH ROW EXECUTE FUNCTION evaluation_runtime.guard_closure();
CREATE TRIGGER runtime_quota AFTER INSERT OR UPDATE ON evaluation_runtime.closures
  FOR EACH ROW EXECUTE FUNCTION evaluation_runtime.charge();
CREATE TRIGGER runtime_retain BEFORE TRUNCATE ON evaluation_runtime.closures
  FOR EACH STATEMENT EXECUTE FUNCTION evaluation_runtime.retain_history();

ALTER TABLE content_runtime.operations DROP CONSTRAINT operations_action_check;
ALTER TABLE content_runtime.operations ADD CONSTRAINT operations_action_check CHECK(action IN ('CONTENT_CREATE',
  'CONTENT_EDIT','CONTENT_PUBLISH','CONTENT_SUCCESSOR','CONTENT_ASSIGN','CONTENT_FILE','CONTENT_REMOVE_FILE',
  'CONTENT_ARCHIVE','CONTENT_WITHDRAW'));

CREATE TABLE content_runtime.closures(
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  kind varchar(10) NOT NULL CHECK(kind IN ('ARCHIVE','WITHDRAW')),
  resource_id bigint NOT NULL, institution_id bigint NOT NULL, class_id bigint NOT NULL, delivery_id bigint,
  operation_id uuid NOT NULL UNIQUE REFERENCES content_runtime.operations(operation_id),
  closed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  CHECK((kind='WITHDRAW')=(delivery_id IS NOT NULL)),
  FOREIGN KEY(resource_id,institution_id) REFERENCES content_runtime.resources(id,institution_id),
  FOREIGN KEY(class_id,institution_id) REFERENCES evaluation_runtime.classes(id,institution_id),
  FOREIGN KEY(delivery_id,resource_id,institution_id,class_id)
    REFERENCES content_runtime.deliveries(id,resource_id,institution_id,class_id)
);
CREATE UNIQUE INDEX content_closure_archive ON content_runtime.closures(resource_id) WHERE kind='ARCHIVE';
CREATE UNIQUE INDEX content_closure_withdraw ON content_runtime.closures(delivery_id) WHERE kind='WITHDRAW';

CREATE FUNCTION content_runtime.guard_closure() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE command content_runtime.operations%ROWTYPE;
BEGIN
  IF TG_OP<>'INSERT' THEN RAISE EXCEPTION 'Retain closure history'; END IF;
  SELECT * INTO command FROM content_runtime.operations
    WHERE operation_id=nullif(current_setting('content_runtime.operation',true),'')::uuid
      AND result IS NULL AND xmin=pg_current_xact_id()::text::xid;
  IF NOT FOUND OR command.operation_id<>NEW.operation_id OR command.institution_id<>NEW.institution_id
     OR command.class_id<>NEW.class_id OR command.resource_id IS DISTINCT FROM NEW.resource_id
     OR command.action<>(CASE NEW.kind WHEN 'ARCHIVE' THEN 'CONTENT_ARCHIVE' ELSE 'CONTENT_WITHDRAW' END) THEN
    RAISE EXCEPTION 'Content closure requires its pending command';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER content_closure BEFORE INSERT OR UPDATE OR DELETE ON content_runtime.closures
  FOR EACH ROW EXECUTE FUNCTION content_runtime.guard_closure();
CREATE TRIGGER content_quota AFTER INSERT OR UPDATE OR DELETE ON content_runtime.closures
  FOR EACH ROW EXECUTE FUNCTION content_runtime.charge();
CREATE TRIGGER content_retain BEFORE TRUNCATE ON content_runtime.closures
  FOR EACH STATEMENT EXECUTE FUNCTION evaluation_runtime.retain_history();
COMMIT;
