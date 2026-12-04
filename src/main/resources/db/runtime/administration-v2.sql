BEGIN;
CREATE TABLE administration_runtime.provision_receipts (
  operation_id uuid PRIMARY KEY,
  actor_id bigint NOT NULL REFERENCES public.user_accounts,
  institution_id bigint NOT NULL REFERENCES evaluation_runtime.institutions,
  class_id bigint NOT NULL,
  role text NOT NULL CHECK (role IN ('DOCENTE','ESTUDIANTE','ADMIN_INSTITUCION')),
  request_hash char(64) NOT NULL,
  membership_id bigint NOT NULL UNIQUE REFERENCES evaluation_runtime.memberships,
  CHECK ((class_id=0)=(role<>'ESTUDIANTE'))
);
CREATE TABLE administration_runtime.school_receipts (
  operation_id uuid PRIMARY KEY,
  actor_id bigint NOT NULL REFERENCES public.user_accounts,
  name text NOT NULL,
  institution_id bigint NOT NULL UNIQUE REFERENCES evaluation_runtime.institutions
);
COMMIT;
