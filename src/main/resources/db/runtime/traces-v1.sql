-- Trazabilidad de los intentos institucionales: incidencias de foco, intentos de salida, herramientas permitidas
-- e hitos del ciclo de vida (inicio, envío, salida). Equivale a evaluation_attempt_events del recorrido original.
-- Se aplica una sola vez, con los escritores detenidos, después de evaluation-v1.sql. Como closures-v1.sql, vive en
-- el esquema evaluation_runtime y no toca el catálogo congelado de T11-B10 (esquema public).
-- Solo inserción: nada se edita ni se borra. Nunca guarda respuestas, claves ni contenido de otras pestañas.
BEGIN;
SELECT version FROM evaluation_runtime.contract WHERE version=1;
DO $guard$
BEGIN
  IF to_regclass('evaluation_runtime.attempt_events') IS NOT NULL THEN RAISE EXCEPTION 'Attempt traces already installed'; END IF;
END $guard$;

CREATE TABLE evaluation_runtime.attempt_events(
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  institution_id bigint NOT NULL, class_id bigint NOT NULL, resource_id bigint NOT NULL,
  delivery_id bigint NOT NULL, revision_id bigint NOT NULL, attempt_id bigint NOT NULL REFERENCES evaluation_runtime.attempts,
  account_id bigint NOT NULL,
  event_type varchar(24) NOT NULL CHECK(event_type IN ('TAB_HIDDEN','TAB_VISIBLE','WINDOW_BLUR','WINDOW_FOCUS',
    'NAVIGATION_BLOCKED','TOOL_OPENED','TOOL_RETURNED','EXIT_ATTEMPTED',
    'ATTEMPT_STARTED','ATTEMPT_SUBMITTED','TIME_EXPIRED','ATTEMPT_EXITED')),
  description varchar(200), metadata varchar(200),
  occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX runtime_attempt_events_attempt ON evaluation_runtime.attempt_events(attempt_id, occurred_at, id);
-- Cada hito se registra una sola vez por intento, también ante reintentos de la misma operación.
CREATE UNIQUE INDEX runtime_attempt_events_milestone ON evaluation_runtime.attempt_events(attempt_id, event_type)
  WHERE event_type IN ('ATTEMPT_STARTED','ATTEMPT_SUBMITTED','TIME_EXPIRED','ATTEMPT_EXITED');

-- Defensa en profundidad: el evento pertenece al intento y a su cuenta; las incidencias, solo con el intento abierto.
CREATE FUNCTION evaluation_runtime.guard_attempt_event() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE a evaluation_runtime.attempts%ROWTYPE;
BEGIN
  IF TG_OP<>'INSERT' THEN RAISE EXCEPTION 'Retain attempt traces'; END IF;
  SELECT * INTO a FROM evaluation_runtime.attempts WHERE id=NEW.attempt_id;
  IF NOT FOUND OR (a.institution_id,a.class_id,a.resource_id,a.delivery_id,a.revision_id,a.account_id)
     IS DISTINCT FROM (NEW.institution_id,NEW.class_id,NEW.resource_id,NEW.delivery_id,NEW.revision_id,NEW.account_id) THEN
    RAISE EXCEPTION 'Attempt trace scope mismatch';
  END IF;
  IF NEW.event_type NOT IN ('ATTEMPT_STARTED','ATTEMPT_SUBMITTED','TIME_EXPIRED','ATTEMPT_EXITED')
     AND (a.status<>'IN_PROGRESS' OR NEW.occurred_at>=a.deadline) THEN
    RAISE EXCEPTION 'Attempt trace requires an open attempt';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER runtime_attempt_event BEFORE INSERT OR UPDATE OR DELETE ON evaluation_runtime.attempt_events
  FOR EACH ROW EXECUTE FUNCTION evaluation_runtime.guard_attempt_event();
CREATE TRIGGER runtime_quota AFTER INSERT OR UPDATE ON evaluation_runtime.attempt_events
  FOR EACH ROW EXECUTE FUNCTION evaluation_runtime.charge();
CREATE TRIGGER runtime_retain BEFORE TRUNCATE ON evaluation_runtime.attempt_events
  FOR EACH STATEMENT EXECUTE FUNCTION evaluation_runtime.retain_history();
COMMIT;
