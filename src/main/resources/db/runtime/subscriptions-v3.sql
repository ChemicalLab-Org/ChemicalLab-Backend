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

-- 5. Cambio de método de pago. Mercado Pago solo documenta cambiar la tarjeta con un card_token_id generado por el
-- integrador (la tarjeta pasaría por ChemicalLab), así que se crea una NUEVA autorización con primer cobro en la fecha
-- del próximo cobro vigente. La autorización nueva vive aquí (sin ocupar el índice de un solo contrato abierto) y solo
-- cuando queda autorizada se convierte, en una misma transacción, en el contrato abierto que reemplaza al anterior.
CREATE TABLE subscription_runtime.method_change (
  ref uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  contract_ref uuid NOT NULL REFERENCES subscription_runtime.contract,
  institution_id bigint NOT NULL REFERENCES subscription_runtime.school,
  plan_version integer NOT NULL REFERENCES subscription_runtime.plan,
  actor_id bigint NOT NULL REFERENCES public.user_accounts,
  authority_id bigint NOT NULL REFERENCES subscription_runtime.authority,
  provider_mode text NOT NULL CHECK (provider_mode IN ('LOCAL_TEST','MERCADO_PAGO_TEST','MERCADO_PAGO_LIVE')),
  first_charge_at timestamptz NOT NULL,
  provider_id text UNIQUE,
  provider_status text,
  provider_modified timestamptz,
  provider_payer bigint CHECK (provider_payer > 0),
  checkout_url text,
  next_charge timestamptz,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  sent_at timestamptz,
  cancel_requested_at timestamptz,
  closed_at timestamptz,
  outcome text CHECK (outcome IN ('ACTIVATED','WITHDRAWN','SUPERSEDED','EXPIRED','REJECTED')),
  reconcile_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  attempts integer NOT NULL DEFAULT 0,
  CHECK (outcome <> 'ACTIVATED' OR closed_at IS NOT NULL)
);
CREATE UNIQUE INDEX subscription_one_open_method_change ON subscription_runtime.method_change(institution_id)
  WHERE closed_at IS NULL;
CREATE INDEX subscription_method_change_reconcile ON subscription_runtime.method_change(reconcile_at)
  WHERE closed_at IS NULL;

CREATE FUNCTION subscription_runtime.method_change_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'Payment method changes are permanent'; END IF;
  IF TG_OP = 'UPDATE' THEN
    IF NEW.ref <> OLD.ref OR NEW.contract_ref <> OLD.contract_ref OR NEW.first_charge_at <> OLD.first_charge_at
        OR NEW.institution_id <> OLD.institution_id OR NEW.provider_mode <> OLD.provider_mode
        OR (OLD.closed_at IS NOT NULL AND NEW.closed_at IS DISTINCT FROM OLD.closed_at)
        OR (OLD.outcome IS NOT NULL AND NEW.outcome IS DISTINCT FROM OLD.outcome) THEN
      RAISE EXCEPTION 'Payment method change evidence is immutable';
    END IF;
    RETURN NEW;
  END IF;
  -- La nueva autorización cobra por primera vez en el próximo cobro del contrato autorizado que reemplaza.
  IF NOT EXISTS (SELECT 1 FROM subscription_runtime.contract c
      WHERE c.ref = NEW.contract_ref AND c.institution_id = NEW.institution_id AND c.provider_mode = NEW.provider_mode
        AND c.closed_at IS NULL AND c.cancel_requested_at IS NULL AND c.provider_status = 'authorized'
        AND c.next_charge = NEW.first_charge_at AND c.next_charge > clock_timestamp()) THEN
    RAISE EXCEPTION 'A payment method change must start on the next charge of an authorized open contract';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER subscription_method_change_guard BEFORE INSERT OR UPDATE OR DELETE ON subscription_runtime.method_change
  FOR EACH ROW EXECUTE FUNCTION subscription_runtime.method_change_guard();

-- Linaje: el contrato que nace de un cambio de método conserva la referencia del contrato reemplazado.
ALTER TABLE subscription_runtime.contract ADD COLUMN replaces uuid REFERENCES subscription_runtime.contract;
CREATE UNIQUE INDEX subscription_contract_replaced_once ON subscription_runtime.contract(replaces) WHERE replaces IS NOT NULL;

CREATE OR REPLACE FUNCTION subscription_runtime.first_charge_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'UPDATE' THEN
    IF NEW.first_charge_at IS DISTINCT FROM OLD.first_charge_at OR NEW.replaces IS DISTINCT FROM OLD.replaces THEN
      RAISE EXCEPTION 'Subscription first charge date is immutable';
    END IF;
    IF OLD.provider_payer IS NOT NULL AND NEW.provider_payer IS DISTINCT FROM OLD.provider_payer THEN
      RAISE EXCEPTION 'Subscription payer is immutable';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.replaces IS NOT NULL THEN
    -- Reemplazo: misma fecha que su cambio de método, aún futura, y el contrato anterior ya cerrado en esta transacción.
    IF NOT EXISTS (SELECT 1 FROM subscription_runtime.method_change m JOIN subscription_runtime.contract c ON c.ref = m.contract_ref
        WHERE m.ref = NEW.ref AND m.contract_ref = NEW.replaces AND m.institution_id = NEW.institution_id
          AND m.first_charge_at = NEW.first_charge_at AND NEW.first_charge_at > clock_timestamp()
          AND c.closed_at IS NOT NULL AND c.cancel_requested_at IS NOT NULL) THEN
      RAISE EXCEPTION 'A replacement contract must match its payment method change';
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
COMMIT;
