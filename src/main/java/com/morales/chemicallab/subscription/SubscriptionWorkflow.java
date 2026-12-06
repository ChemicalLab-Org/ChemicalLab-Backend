package com.morales.chemicallab.subscription;

import com.fasterxml.jackson.databind.JsonNode;
import com.morales.chemicallab.subscription.SubscriptionLedger.Contract;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.morales.chemicallab.subscription.MercadoPagoSubscriptions.*;

@Service
class SubscriptionWorkflow {
    static final Set<String> TOPICS = Set.of("subscription_preapproval", "subscription_authorized_payment", "payment");
    private static final Set<String> RECURRENCE = Set.of("pending", "authorized", "paused", "cancelled");
    private static final ZoneId LIMA = ZoneId.of("America/Lima");
    private static final Logger LOG = LoggerFactory.getLogger(SubscriptionWorkflow.class);

    private final SubscriptionSettings settings;
    private final SubscriptionLedger ledger;
    private final MercadoPagoSubscriptions provider;

    SubscriptionWorkflow(SubscriptionSettings settings, SubscriptionLedger ledger, MercadoPagoSubscriptions provider) {
        this.settings = settings;
        this.ledger = ledger;
        this.provider = provider;
    }

    /**
     * Cobros reales: la cuenta vendedora no puede ser de prueba. Si se comprueba lo contrario, el arranque falla;
     * si Mercado Pago no responde, la comprobación se repite antes de cada alta o cancelación.
     */
    @EventListener(ApplicationReadyEvent.class)
    void verifyLiveSeller() {
        if (!settings.live() || !settings.paymentsEnabled()) return;
        boolean matches;
        try {
            matches = provider.sellerMatches(provider.me());
        } catch (Unverified ex) {
            LOG.warn("Live seller verification deferred: Mercado Pago did not answer");
            return;
        }
        if (!matches) throw new IllegalStateException("The configured seller is not a live Mercado Pago Peru account");
    }

    void checkout(long school, long actor) {
        String payerEmail = ledger.payerEmail(actor);
        var contract = ledger.reserve(school, actor);
        if (contract.sentAt() != null || contract.cancelAt() != null) return;
        try {
            provider.verifySeller();
        } catch (Unverified ex) {
            logCheckoutFailure("checkout", "verify_seller", contract.ref(), ex);
            ledger.audit(school, actor, contract.ref(), "SELLER_UNVERIFIED", null);
            return;
        }
        if (!ledger.claimCreation(contract)) return;
        String step = "create";
        try {
            var created = provider.create(contract.ref(), contract.institutionId(), contract.plan().monthlyAmount(),
                    contract.plan().currency(), contract.firstChargeAt(), payerEmail);
            String id = checkedId(created.path("id").asText());
            step = "read_subscription";
            var remote = provider.subscription(id);
            step = "observe";
            observeContract(contract, remote, id);
        } catch (Unverified ex) {
            // The POST may have committed. Retain the reservation and recover using the reference.
            logCheckoutFailure("checkout", step, contract.ref(), ex);
            ledger.audit(school, actor, contract.ref(), "CHECKOUT_UNCERTAIN", null);
        }
    }

    /** Solo paso, nombre de la condición y referencia del contrato: ningún valor del proveedor ni dato del pagador. */
    private static void logCheckoutFailure(String flow, String step, UUID ref, Unverified ex) {
        LOG.warn("Subscription {} not verified: step={} condition={} ref={}", flow, step, ex.reason(), ref);
    }

    private static String reasonOf(RuntimeException ex) {
        return ex instanceof Unverified unverified ? unverified.reason() : ex.getClass().getSimpleName();
    }

    @Scheduled(fixedDelayString = "${app.subscriptions.work-delay-ms:60000}")
    void reconcile() {
        if (!settings.paymentsEnabled()) return;
        for (int i = 0; i < 12; i++) {
            var batch = ledger.dueNotices();
            if (batch.isEmpty()) break;
            var notice = batch.get(0);
            boolean matched = false;
            try {
                matched = process(notice.kind(), notice.resource());
            } catch (RuntimeException ex) {
                LOG.warn("Subscription notification verification deferred: condition={}", reasonOf(ex));
            }
            ledger.noticeResult(notice, matched || notice.attempts() >= 10);
        }
        for (int i = 0; i < 6; i++) {
            var batch = ledger.dueContracts();
            if (batch.isEmpty()) break;
            var contract = batch.get(0);
            boolean resolved = false;
            try {
                resolved = process(contract);
            } catch (RuntimeException ex) {
                LOG.warn("Subscription reconciliation deferred: condition={} ref={}", reasonOf(ex), contract.ref());
            }
            ledger.reconciliationResult(contract, resolved);
        }
        for (int i = 0; i < 4; i++) {
            var batch = ledger.dueChanges();
            if (batch.isEmpty()) break;
            var change = batch.get(0);
            boolean resolved = false;
            try {
                resolved = processChange(change);
            } catch (RuntimeException ex) {
                LOG.warn("Payment method change reconciliation deferred: condition={} ref={}", reasonOf(ex), change.ref());
            }
            ledger.changeResult(change, resolved);
        }
    }

    /**
     * Cambio de método de pago: nueva autorización en Mercado Pago con primer cobro en la fecha del próximo cobro
     * vigente. La anterior sigue cobrando hasta que la nueva queda autorizada; recién entonces se cancela.
     */
    void changeMethod(long school, long actor) {
        String payerEmail = ledger.payerEmail(actor);
        var change = ledger.requestMethodChange(school, actor);
        if (change.sentAt() != null || change.cancelAt() != null) return;
        try {
            provider.verifySeller();
        } catch (Unverified ex) {
            logCheckoutFailure("method-change", "verify_seller", change.ref(), ex);
            ledger.audit(school, actor, null, "SELLER_UNVERIFIED", null);
            return;
        }
        if (!ledger.claimChange(change)) return;
        String step = "create";
        try {
            var created = provider.create(change.ref(), change.institutionId(), change.plan().monthlyAmount(),
                    change.plan().currency(), change.firstChargeAt(), payerEmail);
            String id = checkedId(created.path("id").asText());
            step = "read_subscription";
            var remote = provider.subscription(id);
            step = "observe";
            observeContract(change, remote, id);
        } catch (Unverified ex) {
            logCheckoutFailure("method-change", step, change.ref(), ex);
            ledger.audit(school, actor, null, "METHOD_CHANGE_UNCERTAIN", null);
        }
    }

    private boolean processChange(Contract change) {
        if (change.sentAt() == null) {
            ledger.closeUnsentChange(change);
            return true;
        }
        String id = change.providerId();
        if (id == null) {
            List<String> ids = provider.find(change.ref());
            if (ids.size() != 1) return false;
            id = ids.get(0);
        }
        String status = observeContract(change, provider.subscription(id), id);
        var current = ledger.change(change.ref());
        if (current == null || current.closedAt() != null) return true;
        if (!"cancelled".equals(status) && current.cancelAt() != null) {
            provider.cancel(id);
            return "cancelled".equals(observeContract(current, provider.subscription(id), id));
        }
        if ("pending".equals(status)) ledger.expireChange(current);
        return true;
    }

    private boolean process(Contract contract) {
        if (contract.change()) return processChange(contract);
        if (contract.sentAt() == null) {
            ledger.closeUnsent(contract);
            return true;
        }
        String id = contract.providerId();
        if (id == null) {
            List<String> ids = provider.find(contract.ref());
            if (ids.size() != 1) return false;
            id = ids.get(0);
        }
        var remote = provider.subscription(id);
        String status = observeContract(contract, remote, id);
        boolean abandoned = "pending".equals(status) && ledger.authority(contract.institutionId(), contract.actorId()) == null;
        if (!"cancelled".equals(status) && (contract.cancelAt() != null || abandoned)) {
            // The PUT sets a final state. Re-read before issuing it and verify the resulting state.
            provider.cancel(id);
            status = observeContract(contract, provider.subscription(id), id);
            return "cancelled".equals(status);
        }
        if (!"pending".equals(status)) {
            var observed = ledger.contract(contract.ref());
            for (String invoice : provider.invoices("preapproval_id", id, 0)) {
                observeInvoice(provider.invoice(invoice), invoice, null, observed, id);
            }
        }
        return true;
    }

    private boolean process(String topic, String id) {
        return switch (topic) {
            case "subscription_preapproval" -> {
                var subscription = provider.subscription(id);
                var contract = recoverableContract(subscription, id);
                if (contract == null) yield false;
                observeContract(contract, subscription, id);
                yield true;
            }
            case "subscription_authorized_payment" -> observeInvoice(provider.invoice(id), id, null, null, null);
            case "payment" -> {
                var related = provider.invoices("payment_id", id, 0);
                if (related.isEmpty()) yield false;
                require(related.size() == 1);
                String invoice = related.get(0);
                yield observeInvoice(provider.invoice(invoice), invoice, id, null, null);
            }
            default -> true;
        };
    }

    private Contract recoverableContract(JsonNode subscription, String id) {
        var contract = byReference(subscription);
        if (contract == null || contract.sentAt() == null) return null;
        // A notification does not resolve a lost creation if the exact reference still matches multiple objects.
        if (contract.providerId() == null && !provider.find(contract.ref()).equals(List.of(id))) {
            return null;
        }
        return contract;
    }

    private Contract byReference(JsonNode node) {
        String reference = node.path("external_reference").asText();
        try {
            UUID ref = UUID.fromString(reference);
            if (!ref.toString().equals(reference)) return null;
            var contract = ledger.contract(ref);
            return contract != null ? contract : ledger.change(ref);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private String observeContract(Contract contract, JsonNode node, String id) {
        require(id.equals(node.path("id").asText()), "id");
        require(contract.providerId() == null || id.equals(contract.providerId()), "provider_id");
        var recurring = node.path("auto_recurring");
        String rawStatus = node.path("status").asText();
        String status = "canceled".equals(rawStatus) ? "cancelled" : rawStatus;
        long payer = node.path("payer_id").asLong();
        require(contract.ref().toString().equals(node.path("external_reference").asText()), "external_reference");
        require(node.path("collector_id").asLong() == settings.sellerId(), "collector_id");
        require(node.path("application_id").asLong() == settings.applicationId(), "application_id");
        require(!node.hasNonNull("live_mode") || node.path("live_mode").asBoolean() == settings.live(), "live_mode");
        require(RECURRENCE.contains(status), "status");
        require(expectedPayer(contract, payer) || payer == 0 && ("pending".equals(status) || "cancelled".equals(status)), "payer");
        require(recurring.path("frequency").asInt() == 1 && "months".equals(recurring.path("frequency_type").asText()), "recurrence");
        require(contract.plan().currency().equals(recurring.path("currency_id").asText()), "currency");
        require(amount(recurring, "transaction_amount", contract.plan().monthlyAmount()), "amount");
        require(!node.hasNonNull("preapproval_plan_id"), "preapproval_plan_id");
        require(freeTrialAcceptable(contract.firstChargeAt(), recurring), "free_trial");
        OffsetDateTime version = time(node, "last_modified");
        require(version != null, "last_modified");
        String checkout = null;
        if ("pending".equals(status) && node.hasNonNull("init_point")) {
            URI url;
            try { url = URI.create(node.path("init_point").asText()); }
            catch (IllegalArgumentException ex) { throw new Unverified("checkout_link"); }
            require(settings.checkoutAllowed(url), "checkout_link");
            checkout = url.toString();
        }
        var next = time(node, "next_payment_date");
        boolean respected = "cancelled".equals(status)
                || firstChargeRespected(contract.firstChargeAt(), status, node, next, OffsetDateTime.now());
        if (!respected) {
            LOG.warn("Subscription not verified: step=observe condition=first_charge_date ref={}", contract.ref());
        }
        Long observedPayer = payer > 0 ? payer : null;
        if (contract.change()) {
            // Cambio de método: la autorización nueva solo reemplaza a la anterior si quedó autorizada con la fecha exacta.
            return ledger.observeChange(contract, id, status, version, respected ? checkout : null, next, observedPayer, respected);
        }
        if (!respected) {
            // Sin checkout expuesto: la autorización se cancela en la reconciliación y nada se cobra antes de la fecha.
            ledger.observeContract(contract, id, status, version, null, next, observedPayer);
            ledger.rejectFirstCharge(contract);
            return status;
        }
        ledger.observeContract(contract, id, status, version, checkout, next, observedPayer);
        return status;
    }

    /**
     * free_trial solo se acepta como el primer cobro diferido que pedimos. Mercado Pago (sandbox) lo modela como una prueba
     * gratuita de N días desde la creación. Se acepta únicamente si el contrato tiene firstChargeAt y free_trial es un
     * objeto con frequency entera positiva y frequency_type days o months. Todo lo demás se rechaza: cualquier free_trial sin
     * firstChargeAt; un valor que no sea objeto ("" , número, lista); el objeto vacío {}; frequency 0, negativa, decimal,
     * texto o ausente; y frequency_type desconocido o ausente. Ausente o null (hasNonNull falso) significa sin prueba gratuita.
     */
    static boolean freeTrialAcceptable(OffsetDateTime firstChargeAt, JsonNode recurring) {
        if (!recurring.hasNonNull("free_trial")) return true;
        if (firstChargeAt == null) return false;
        var trial = recurring.path("free_trial");
        var frequency = trial.path("frequency");
        return trial.isObject() && frequency.isIntegralNumber() && frequency.asLong() > 0
                && Set.of("days", "months").contains(trial.path("frequency_type").asText());
    }

    private boolean expectedPayer(Contract contract, long payer) {
        if (payer <= 0) return false;
        if (contract.payer() != null && contract.payer() != payer) return false;
        return settings.live() || payer == settings.buyerId();
    }

    /** Cuánto puede retrasarse el primer cobro respecto de la fecha pedida: 24 h de la prueba de N días enteros más 5 min. */
    static final java.time.Duration MAX_LATE = java.time.Duration.ofHours(24).plusMinutes(5);

    /**
     * Primer cobro diferido (pago preparado en la prueba). Propiedad de seguridad: nunca se cobra antes de la fecha pedida
     * y no se retrasa más de 24 h (+5 min). Mercado Pago (sandbox) convierte la fecha en una prueba gratuita de N días
     * enteros contados desde la creación (N redondeado hacia arriba), así que el cobro cae entre 0 y 24 h después de lo pedido,
     * posiblemente en otro día calendario.
     * <ul>
     * <li>Pendiente: start_date debe devolverse y ser el día de Lima solicitado (se compara el día porque el proveedor
     *     puede normalizar la hora).</li>
     * <li>Autorizada y antes de la fecha, sin cuotas cobradas: next_payment_date en [firstChargeAt, firstChargeAt + 24 h + 5 min].
     *     El límite inferior se trunca al segundo porque Mercado Pago devuelve fechas sin fracciones; es una tolerancia
     *     menor a 1 s a favor de no rechazar un cobro legítimo y nunca permite cobrar un segundo entero antes.</li>
     * <li>Alcanzada la fecha o con cuotas cobradas: el próximo cobro no puede ser anterior al día pedido (lógica previa).</li>
     * </ul>
     */
    static boolean firstChargeRespected(OffsetDateTime first, String status, JsonNode node, OffsetDateTime next,
                                        OffsetDateTime now) {
        if (first == null) return true;
        var earliest = first.atZoneSameInstant(LIMA).toLocalDate();
        var start = time(node.path("auto_recurring"), "start_date");
        if (start != null && !start.atZoneSameInstant(LIMA).toLocalDate().equals(earliest)) return false;
        if ("pending".equals(status)) return start != null;
        if (next == null) return false;
        boolean charged = node.path("summarized").path("charged_quantity").asInt(0) > 0;
        if (first.isAfter(now) && !charged) {
            return !next.isBefore(first.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
                    && !next.isAfter(first.plus(MAX_LATE));
        }
        return !next.atZoneSameInstant(LIMA).toLocalDate().isBefore(earliest);
    }

    private boolean observeInvoice(JsonNode invoice, String invoiceId, String notifiedPayment, Contract known, String knownId) {
        require(invoiceId.equals(invoice.path("id").asText()));
        String subscriptionId = checkedId(invoice.path("preapproval_id").asText());
        if (knownId != null) require(knownId.equals(subscriptionId));
        Contract contract = known;
        if (contract == null) {
            var subscription = provider.subscription(subscriptionId);
            contract = recoverableContract(subscription, subscriptionId);
            if (contract == null) return false;
            observeContract(contract, subscription, subscriptionId);
            // Un cambio de método aún no activado no tiene facturas propias: se reintenta tras su activación.
            contract = ledger.contract(contract.ref());
            if (contract == null) return false;
        }
        require(contract.ref().toString().equals(invoice.path("external_reference").asText())
                && contract.plan().currency().equals(invoice.path("currency_id").asText())
                && amount(invoice, "transaction_amount", contract.plan().monthlyAmount()));
        var due = time(invoice, "debit_date");
        var version = time(invoice, "last_modified");
        require(due != null && version != null);
        String paymentId = invoice.path("payment").path("id").asText("");
        String status = "PENDING";
        OffsetDateTime approved = null;
        String brand = null, lastFour = null, rejection = null;
        if (notifiedPayment != null) require(notifiedPayment.equals(paymentId));
        if (!paymentId.isBlank()) {
            var payment = provider.payment(paymentId);
            require(paymentId.equals(payment.path("id").asText())
                    && payment.path("collector_id").asLong() == settings.sellerId()
                    && contract.payer() != null && payment.path("payer").path("id").asLong() == contract.payer()
                    && payment.path("live_mode").isBoolean() && payment.path("live_mode").asBoolean() == settings.live()
                    && contract.plan().currency().equals(payment.path("currency_id").asText())
                    && amount(payment, "transaction_amount", contract.plan().monthlyAmount())
                    && (!payment.hasNonNull("external_reference")
                        || contract.ref().toString().equals(payment.path("external_reference").asText())));
            var paymentVersion = time(payment, "date_last_updated");
            require(paymentVersion != null);
            if (paymentVersion.isAfter(version)) version = paymentVersion;
            status = paymentStatus(payment);
            if ("APPROVED".equals(status)) {
                approved = time(payment, "date_approved");
                require(approved != null);
            }
            // Solo datos enmascarados: marca del medio y últimos 4 dígitos, si Mercado Pago los devuelve.
            String method = payment.path("payment_method_id").asText("").toLowerCase(java.util.Locale.ROOT);
            brand = method.matches("[a-z0-9_]{1,30}") ? method : null;
            String digits = payment.path("card").path("last_four_digits").asText("");
            lastFour = digits.matches("[0-9]{4}") ? digits : null;
            if ("FAILED".equals(status)) rejection = rejectionCategory(payment.path("status_detail").asText(""));
        }
        // Debit date identifies the billing cycle. Late approval cannot invent an extra cycle.
        var end = due.atZoneSameInstant(LIMA).plusMonths(1).toOffsetDateTime();
        ledger.observeInvoice(contract, invoiceId, paymentId.isBlank() ? null : paymentId, status, version, due, end, approved,
                new SubscriptionLedger.Charge(contract.plan().monthlyAmount(), contract.plan().currency(), brand, lastFour, rejection));
        return true;
    }

    /** Categoría simple del rechazo (sin texto técnico del emisor) a partir de status_detail de Mercado Pago. */
    static String rejectionCategory(String detail) {
        if ("cc_rejected_insufficient_amount".equals(detail)) return "INSUFFICIENT_FUNDS";
        if (detail.startsWith("cc_rejected_bad_filled")) return "CARD_DATA";
        if (Set.of("cc_rejected_call_for_authorize", "cc_rejected_card_disabled", "cc_rejected_max_attempts",
                "cc_rejected_duplicated_payment", "cc_rejected_invalid_installments", "cc_rejected_card_error").contains(detail)) {
            return "ISSUER_DECLINED";
        }
        if (Set.of("cc_rejected_blacklist", "cc_rejected_high_risk", "cc_rejected_fraud").contains(detail)) return "SECURITY";
        return "OTHER";
    }

    private static String paymentStatus(JsonNode payment) {
        String status = payment.path("status").asText();
        var refunded = payment.path("transaction_amount_refunded");
        if (Set.of("refunded", "charged_back").contains(status) || refunded.decimalValue().signum() > 0
                || refunded.isTextual() && !amount(payment, "transaction_amount_refunded", java.math.BigDecimal.ZERO)) {
            return "REVERSED";
        }
        return switch (status) {
            case "approved" -> "APPROVED";
            case "rejected", "cancelled" -> "FAILED";
            default -> "PENDING";
        };
    }
}
