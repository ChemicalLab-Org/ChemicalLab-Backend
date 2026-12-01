BEGIN;
CREATE TABLE subscription_runtime.courtesy_version (version integer PRIMARY KEY CHECK (version=1));
INSERT INTO subscription_runtime.courtesy_version VALUES (1);

CREATE TABLE subscription_runtime.courtesy (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  operation_id uuid NOT NULL UNIQUE,
  grant_id uuid NOT NULL REFERENCES subscription_runtime.courtesy(operation_id),
  institution_id bigint NOT NULL REFERENCES subscription_runtime.school,
  actor_id bigint NOT NULL REFERENCES public.user_accounts,
  action text NOT NULL CHECK (action IN ('GRANT','EXTEND','WITHDRAW')),
  starts_at timestamptz NOT NULL,
  ends_at timestamptz NOT NULL CHECK (ends_at>starts_at),
  reason text NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
  recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  CHECK ((action='GRANT')=(grant_id=operation_id))
);
CREATE INDEX courtesy_school ON subscription_runtime.courtesy(institution_id,id DESC);
CREATE VIEW subscription_runtime.current_courtesy AS
  SELECT DISTINCT ON (institution_id,grant_id) *
    FROM subscription_runtime.courtesy ORDER BY institution_id,grant_id,id DESC;
CREATE TRIGGER courtesy_immutable BEFORE UPDATE OR DELETE ON subscription_runtime.courtesy
  FOR EACH ROW EXECUTE FUNCTION subscription_runtime.immutable();
CREATE TRIGGER courtesy_no_truncate BEFORE TRUNCATE ON subscription_runtime.courtesy
  FOR EACH STATEMENT EXECUTE FUNCTION subscription_runtime.immutable();
COMMIT;
