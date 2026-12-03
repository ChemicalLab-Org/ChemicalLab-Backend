BEGIN;

CREATE TABLE administration_runtime.support_operations (
  operation_id uuid PRIMARY KEY,
  institution_id bigint NOT NULL REFERENCES evaluation_runtime.institutions,
  membership_id bigint NOT NULL,
  actor_id bigint NOT NULL REFERENCES public.user_accounts,
  action text NOT NULL CHECK (action IN ('CREATE','EDIT','SUSPEND','RESUME')),
  request_hash char(64) NOT NULL,
  reason text NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  FOREIGN KEY (membership_id,institution_id) REFERENCES evaluation_runtime.memberships(id,institution_id)
);
CREATE INDEX support_operations_member ON administration_runtime.support_operations(institution_id,membership_id,created_at DESC);
CREATE TRIGGER immutable_history BEFORE UPDATE OR DELETE ON administration_runtime.support_operations
  FOR EACH ROW EXECUTE FUNCTION evaluation_runtime.retain_history();
CREATE TRIGGER retain_history BEFORE TRUNCATE ON administration_runtime.support_operations
  FOR EACH STATEMENT EXECUTE FUNCTION evaluation_runtime.retain_history();

COMMIT;
