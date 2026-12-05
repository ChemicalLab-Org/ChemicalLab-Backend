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
COMMIT;
