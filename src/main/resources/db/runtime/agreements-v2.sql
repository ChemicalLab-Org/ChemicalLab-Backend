BEGIN;
CREATE TABLE agreement_runtime.school_contract_template (
  version integer PRIMARY KEY CHECK (version>0),
  body text NOT NULL CHECK (char_length(btrim(body)) BETWEEN 100 AND 95000),
  body_sha256 text NOT NULL CHECK (body_sha256=encode(sha256(convert_to(body,'UTF8')),'hex')),
  CHECK (body !~ '\{\{[A-Z_]+\}\}'),
  CHECK (body !~* '(^|\n)[[:blank:]]*[*_#]*[[:blank:]]*borrador([[:blank:].!*_]|$)')
);
CREATE TRIGGER school_contract_immutable BEFORE UPDATE OR DELETE ON agreement_runtime.school_contract_template
  FOR EACH ROW EXECUTE FUNCTION agreement_runtime.reject_mutation();
CREATE TRIGGER school_contract_no_truncate BEFORE TRUNCATE ON agreement_runtime.school_contract_template
  FOR EACH STATEMENT EXECUTE FUNCTION agreement_runtime.reject_mutation();
COMMIT;
