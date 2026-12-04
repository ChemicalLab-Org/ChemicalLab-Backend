BEGIN;

CREATE OR REPLACE VIEW agreement_runtime.current_authorities AS
  SELECT latest.* FROM (
    SELECT DISTINCT ON (series_id,actor_id,subject_id) * FROM agreement_runtime.authorities
    ORDER BY series_id,actor_id,subject_id,id DESC
  ) latest
  JOIN agreement_runtime.series s ON s.id=latest.series_id
  WHERE latest.result='VERIFIED' AND (latest.valid_until IS NULL OR latest.valid_until>statement_timestamp())
    AND (latest.authority<>'INSTITUTION' OR EXISTS (
      SELECT 1 FROM administration_runtime.principals p JOIN evaluation_runtime.memberships m ON m.id=p.membership_id
      WHERE p.institution_id=s.institution_id AND m.account_id=latest.actor_id
    ));

CREATE OR REPLACE VIEW subscription_runtime.current_authority AS
  SELECT id,institution_id,account_id,granted_by,evidence_ref,valid_until,at FROM (
    SELECT DISTINCT ON (institution_id,account_id) *
    FROM subscription_runtime.authority ORDER BY institution_id,account_id,id DESC
  ) a WHERE (indefinite OR valid_until>statement_timestamp()) AND (
    EXISTS (
      SELECT 1 FROM administration_runtime.principals p JOIN evaluation_runtime.memberships m ON m.id=p.membership_id
      WHERE p.institution_id=a.institution_id AND m.account_id=a.account_id
    )
  );

COMMIT;
