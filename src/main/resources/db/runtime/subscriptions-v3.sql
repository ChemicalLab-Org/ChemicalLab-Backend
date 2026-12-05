-- Suscripciones v3 (aditivo sobre v1 y v2; no modifica filas existentes).
-- 1. Pago preparado durante la prueba: la autorización recurrente fija su primer cobro en el fin de la prueba.
BEGIN;
CREATE TABLE subscription_runtime.billing_version (version integer PRIMARY KEY CHECK (version=1));
INSERT INTO subscription_runtime.billing_version VALUES (1);
CREATE TRIGGER billing_version_immutable BEFORE UPDATE OR DELETE ON subscription_runtime.billing_version
  FOR EACH ROW EXECUTE FUNCTION subscription_runtime.immutable();

-- first_charge_at: fecha solicitada al proveedor para el primer cobro (NULL = cobro inmediato, como en v1).
-- provider_payer: pagador observado en la autorización; las facturas deben pertenecer a ese mismo pagador.
ALTER TABLE subscription_runtime.contract
  ADD COLUMN first_charge_at timestamptz,
  ADD COLUMN provider_payer bigint CHECK (provider_payer > 0);

CREATE FUNCTION subscription_runtime.first_charge_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'UPDATE' THEN
    IF NEW.first_charge_at IS DISTINCT FROM OLD.first_charge_at THEN
      RAISE EXCEPTION 'Subscription first charge date is immutable';
    END IF;
    IF OLD.provider_payer IS NOT NULL AND NEW.provider_payer IS DISTINCT FROM OLD.provider_payer THEN
      RAISE EXCEPTION 'Subscription payer is immutable';
    END IF;
    RETURN NEW;
  END IF;
  -- Un primer cobro diferido solo puede coincidir con el fin de una prueba aún vigente del mismo colegio.
  IF NEW.first_charge_at IS NOT NULL AND NOT EXISTS (
      SELECT 1 FROM subscription_runtime.school s
      WHERE s.institution_id = NEW.institution_id AND s.trial_end = NEW.first_charge_at
        AND s.trial_end > clock_timestamp()) THEN
    RAISE EXCEPTION 'A deferred first charge must match an ongoing trial end';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER subscription_first_charge_guard BEFORE INSERT OR UPDATE ON subscription_runtime.contract
  FOR EACH ROW EXECUTE FUNCTION subscription_runtime.first_charge_guard();

-- 2. Modo LIVE (apagado por defecto; la API exige además app.subscriptions.live-confirmed=true).
-- Se amplía el CHECK existente: las filas de prueba siguen siendo válidas y los modos nunca se mezclan por consulta.
ALTER TABLE subscription_runtime.contract DROP CONSTRAINT contract_provider_mode_check,
  ADD CONSTRAINT contract_provider_mode_check
    CHECK (provider_mode IN ('LOCAL_TEST','MERCADO_PAGO_TEST','MERCADO_PAGO_LIVE'));

-- 3. Datos para facturación por factura. Solo datos enmascarados que devuelve Mercado Pago (marca y últimos 4);
-- ningún otro dato de tarjeta llega a ChemicalLab. seq ordena y pagina el historial.
ALTER TABLE subscription_runtime.invoice
  ADD COLUMN seq bigint GENERATED ALWAYS AS IDENTITY,
  ADD COLUMN amount numeric(12,2) CHECK (amount > 0),
  ADD COLUMN currency char(3) CHECK (currency ~ '^[A-Z]{3}$'),
  ADD COLUMN method_brand text CHECK (method_brand ~ '^[a-z0-9_]{1,30}$'),
  ADD COLUMN card_last_four char(4) CHECK (card_last_four ~ '^[0-9]{4}$'),
  ADD COLUMN rejection_category text
    CHECK (rejection_category IN ('INSUFFICIENT_FUNDS','CARD_DATA','ISSUER_DECLINED','SECURITY','OTHER'));
CREATE UNIQUE INDEX subscription_invoice_seq ON subscription_runtime.invoice(seq);
CREATE INDEX subscription_invoice_history ON subscription_runtime.invoice(contract_ref,seq DESC);

-- Lo registrado no se reescribe: identidad, ciclo e importe son inmutables; el medio de un cobro aprobado también.
CREATE FUNCTION subscription_runtime.invoice_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'Subscription invoices are permanent'; END IF;
  IF NEW.id <> OLD.id OR NEW.contract_ref <> OLD.contract_ref OR NEW.seq <> OLD.seq
      OR NEW.starts_at <> OLD.starts_at OR NEW.ends_at <> OLD.ends_at
      OR (OLD.amount IS NOT NULL AND NEW.amount IS DISTINCT FROM OLD.amount)
      OR (OLD.currency IS NOT NULL AND NEW.currency IS DISTINCT FROM OLD.currency)
      OR (OLD.status IN ('APPROVED','REVERSED') AND (
          (OLD.method_brand IS NOT NULL AND NEW.method_brand IS DISTINCT FROM OLD.method_brand)
          OR (OLD.card_last_four IS NOT NULL AND NEW.card_last_four IS DISTINCT FROM OLD.card_last_four))) THEN
    RAISE EXCEPTION 'Recorded subscription billing data is immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER subscription_invoice_guard BEFORE UPDATE OR DELETE ON subscription_runtime.invoice
  FOR EACH ROW EXECUTE FUNCTION subscription_runtime.invoice_guard();
CREATE TRIGGER subscription_invoice_no_truncate BEFORE TRUNCATE ON subscription_runtime.invoice
  FOR EACH STATEMENT EXECUTE FUNCTION subscription_runtime.immutable();
COMMIT;
