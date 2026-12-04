BEGIN;

CREATE TABLE administration_runtime.principals (
  institution_id bigint PRIMARY KEY REFERENCES evaluation_runtime.institutions,
  membership_id bigint NOT NULL,
  FOREIGN KEY (membership_id,institution_id) REFERENCES evaluation_runtime.memberships(id,institution_id)
);
CREATE TABLE administration_runtime.representation_reviews (
  operation_id uuid PRIMARY KEY,
  institution_id bigint NOT NULL REFERENCES evaluation_runtime.institutions,
  membership_id bigint NOT NULL,
  operator_id bigint NOT NULL REFERENCES public.user_accounts,
  checked_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  valid_until timestamptz,
  FOREIGN KEY (membership_id,institution_id) REFERENCES evaluation_runtime.memberships(id,institution_id),
  CHECK (valid_until IS NULL OR valid_until>checked_at)
);
CREATE INDEX representation_by_principal ON administration_runtime.representation_reviews(institution_id,membership_id,checked_at DESC);
CREATE TABLE administration_runtime.private_school_documents (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  institution_id bigint NOT NULL REFERENCES evaluation_runtime.institutions,
  operation_id uuid NOT NULL UNIQUE,
  operator_id bigint NOT NULL REFERENCES public.user_accounts,
  filename text NOT NULL,
  bytes bytea NOT NULL CHECK (octet_length(bytes) BETWEEN 1 AND 10485760),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX private_school_document_index ON administration_runtime.private_school_documents(institution_id,created_at DESC);
CREATE TABLE administration_runtime.registration_receipts (
  operation_id uuid PRIMARY KEY REFERENCES administration_runtime.school_receipts,
  actor_id bigint NOT NULL REFERENCES public.user_accounts,
  institution_id bigint NOT NULL UNIQUE REFERENCES evaluation_runtime.institutions,
  request_hash char(64) NOT NULL
);
CREATE TABLE administration_runtime.principal_recoveries (
  operation_id uuid PRIMARY KEY,
  institution_id bigint NOT NULL REFERENCES evaluation_runtime.institutions,
  membership_id bigint NOT NULL,
  operator_id bigint NOT NULL REFERENCES public.user_accounts,
  reason text NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  FOREIGN KEY (membership_id,institution_id) REFERENCES evaluation_runtime.memberships(id,institution_id)
);

DO $migration$
DECLARE check_name text;
BEGIN
  SELECT conname INTO STRICT check_name FROM pg_constraint
  WHERE conrelid='agreement_runtime.authorities'::regclass AND contype='c'
    AND pg_get_constraintdef(oid) LIKE '%VERIFIED%valid_until IS NOT NULL%';
  EXECUTE format('ALTER TABLE agreement_runtime.authorities DROP CONSTRAINT %I',check_name);
END $migration$;
ALTER TABLE agreement_runtime.authorities ADD CONSTRAINT authority_expiry_policy CHECK (
  (result='VERIFIED' AND (authority='INSTITUTION' OR valid_until IS NOT NULL))
  OR (result<>'VERIFIED' AND valid_until IS NULL)
);
ALTER TABLE subscription_runtime.authority ADD COLUMN indefinite boolean NOT NULL DEFAULT false,
  ADD CONSTRAINT subscription_indefinite_policy CHECK (NOT indefinite OR valid_until IS NULL);

CREATE OR REPLACE VIEW agreement_runtime.current_authorities AS
  SELECT latest.* FROM (
    SELECT DISTINCT ON (series_id,actor_id,subject_id) * FROM agreement_runtime.authorities
    ORDER BY series_id,actor_id,subject_id,id DESC
  ) latest
  JOIN agreement_runtime.series s ON s.id=latest.series_id
  WHERE latest.result='VERIFIED' AND (latest.valid_until IS NULL OR latest.valid_until>statement_timestamp())
    AND (latest.authority<>'INSTITUTION' OR NOT EXISTS (
      SELECT 1 FROM administration_runtime.principals p WHERE p.institution_id=s.institution_id
    ) OR EXISTS (
      SELECT 1 FROM administration_runtime.principals p JOIN evaluation_runtime.memberships m ON m.id=p.membership_id
      WHERE p.institution_id=s.institution_id AND m.account_id=latest.actor_id
    ));

CREATE OR REPLACE VIEW subscription_runtime.current_authority AS
  SELECT id,institution_id,account_id,granted_by,evidence_ref,valid_until,at FROM (
    SELECT DISTINCT ON (institution_id,account_id) *
    FROM subscription_runtime.authority ORDER BY institution_id,account_id,id DESC
  ) a WHERE (indefinite OR valid_until>statement_timestamp()) AND (
    NOT EXISTS (SELECT 1 FROM administration_runtime.principals p WHERE p.institution_id=a.institution_id)
    OR EXISTS (
      SELECT 1 FROM administration_runtime.principals p JOIN evaluation_runtime.memberships m ON m.id=p.membership_id
      WHERE p.institution_id=a.institution_id AND m.account_id=a.account_id
    )
  );


CREATE TABLE administration_runtime.ordinary_recoveries (
  operation_id uuid PRIMARY KEY,
  institution_id bigint NOT NULL REFERENCES evaluation_runtime.institutions,
  membership_id bigint NOT NULL,
  operator_id bigint NOT NULL REFERENCES public.user_accounts,
  FOREIGN KEY (membership_id,institution_id) REFERENCES evaluation_runtime.memberships(id,institution_id)
);

ALTER TABLE administration_runtime.provision_receipts DROP CONSTRAINT provision_receipts_check;
ALTER TABLE administration_runtime.provision_receipts DROP CONSTRAINT provision_receipts_role_check;
ALTER TABLE administration_runtime.provision_receipts ADD CHECK (
  role IN ('ESTUDIANTE','DOCENTE','ADMIN_INSTITUCION','GESTOR_USUARIOS','COORDINADOR_ACADEMICO')
);
ALTER TABLE administration_runtime.provision_receipts ADD CHECK (class_id=0 OR role='ESTUDIANTE');

ALTER TABLE evaluation_runtime.roles DROP CONSTRAINT roles_role_check;
ALTER TABLE evaluation_runtime.roles ADD CHECK (
  role IN ('ESTUDIANTE','DOCENTE','ADMIN_INSTITUCION','GESTOR_USUARIOS','COORDINADOR_ACADEMICO')
);

DO $immutable$
DECLARE relation text;
BEGIN
  FOREACH relation IN ARRAY ARRAY['representation_reviews','private_school_documents','principal_recoveries',
                                   'registration_receipts','ordinary_recoveries'] LOOP
    EXECUTE format('CREATE TRIGGER immutable_history BEFORE UPDATE OR DELETE ON administration_runtime.%I
      FOR EACH ROW EXECUTE FUNCTION evaluation_runtime.retain_history()',relation);
    EXECUTE format('CREATE TRIGGER retain_history BEFORE TRUNCATE ON administration_runtime.%I
      FOR EACH STATEMENT EXECUTE FUNCTION evaluation_runtime.retain_history()',relation);
  END LOOP;
END $immutable$;

COMMIT;
