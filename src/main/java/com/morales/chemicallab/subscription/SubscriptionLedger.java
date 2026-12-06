package com.morales.chemicallab.subscription;

import com.morales.chemicallab.agreement.AgreementService;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
public class SubscriptionLedger implements InitializingBean {
    public record Plan(int version, String name, String currency, BigDecimal monthlyAmount, int activeUsers,
                       long storageBytes) {}
    public record School(long id, String name) {}
    public record Options(boolean enabled, List<School> schools, Long nextAfter) {}
    public record Overview(String mode, long institutionId, String name, boolean administrativeActive, String administrativeStatus, boolean paymentsEnabled,
                           boolean canContract, boolean canCancel, Plan plan, int activeUsers, long usedBytes,
                           String status, OffsetDateTime trialStart, OffsetDateTime trialEnd, OffsetDateTime courtesyUntil,
                           OffsetDateTime paidFrom, OffsetDateTime paidUntil, OffsetDateTime nextCharge,
                           String checkoutUrl) {}
    public record Courtesy(long id, java.util.UUID grantId, long actorId, String action, OffsetDateTime startsAt,
                           OffsetDateTime endsAt, String reason, OffsetDateTime recordedAt) {}
    public record CourtesyCommand(UUID operationId, UUID grantId, String action, OffsetDateTime startsAt,
                                  OffsetDateTime endsAt, String reason) {}
    public record Operation(long id, String event, String outcome, OffsetDateTime recordedAt) {}
    record Contract(UUID ref, long institutionId, long actorId, long authorityId, String mode, String providerId,
                    String status, OffsetDateTime sentAt, OffsetDateTime cancelAt, OffsetDateTime closedAt,
                    int attempts, Plan plan, OffsetDateTime firstChargeAt, Long payer, UUID replaces, boolean change) {}
    record Notice(String kind, String resource, String requestId, int attempts) {}

    private static final String COLUMNS = """
            p.version,p.name AS plan_name,p.currency,p.monthly_amount,p.active_users,p.storage_bytes
            """;
    private static final String CONTRACT = """
            SELECT c.*, %s FROM subscription_runtime.contract c JOIN subscription_runtime.plan p ON p.version=c.plan_version
            """.formatted(COLUMNS);
    private static final String AUTHORITY = """
            SELECT a.id FROM subscription_runtime.current_authority a
            JOIN agreement_runtime.valid_memberships m ON m.institution_id=a.institution_id AND m.account_id=a.account_id
            JOIN public.user_accounts u ON u.id=a.account_id AND u.active
            WHERE a.institution_id=:school AND a.account_id=:actor
            """;
    private static final String PAID = """
            SELECT b.starts_at,b.ends_at FROM subscription_runtime.invoice b
            JOIN subscription_runtime.contract c ON c.ref=b.contract_ref
            WHERE c.institution_id=%s AND c.provider_mode=:mode AND b.status='APPROVED'
              AND b.approved_at<=statement_timestamp() AND b.starts_at<=statement_timestamp()
              AND b.ends_at>statement_timestamp()
            """;
    private static final String COURTESY = """
            SELECT max(ends_at) FROM subscription_runtime.current_courtesy
            WHERE institution_id=%s AND action<>'WITHDRAW' AND starts_at<=statement_timestamp()
              AND ends_at>statement_timestamp()
            """;
    // Puente de continuidad: un pago preparado y autorizado cubre el día de su primer cobro mientras el proveedor
    // acredita la cuota (hasta 2 días). Un rechazo o reversión registrado termina el puente de inmediato.
    private static final String BRIDGE = """
            SELECT 1 FROM subscription_runtime.contract f WHERE f.institution_id=%s AND f.provider_mode=:mode
              AND f.first_charge_at IS NOT NULL AND f.closed_at IS NULL AND f.cancel_requested_at IS NULL
              AND f.provider_status='authorized' AND f.first_charge_at<=statement_timestamp()
              AND f.first_charge_at>statement_timestamp()-interval '2 days'
              AND NOT EXISTS (SELECT 1 FROM subscription_runtime.invoice b WHERE b.contract_ref=f.ref
                  AND b.status IN ('FAILED','REVERSED'))
            """;
    private final JdbcClient sql;
    private final SubscriptionSettings settings;
    private final AgreementService agreements;
    private final Environment environment;

    public SubscriptionLedger(JdbcClient sql, SubscriptionSettings settings, AgreementService agreements,
                              Environment environment) {
        this.sql = sql;
        this.settings = settings;
        this.agreements = agreements;
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        settings.validate(environment);
        if (settings.enabled()) {
            sql.sql("SELECT version FROM subscription_runtime.courtesy_version WHERE version=1").query(Integer.class).single();
            sql.sql("SELECT version FROM subscription_runtime.billing_version WHERE version=1").query(Integer.class).single();
        }
    }

    public Options options(long actor, long after) {
        if (!settings.enabled()) return new Options(false, List.of(), null);
        var rows = sql.sql("""
                SELECT i.id,i.name FROM subscription_runtime.school s
                JOIN evaluation_runtime.institutions i ON i.id=s.institution_id
                WHERE s.institution_id>:after AND EXISTS (
                """ + AUTHORITY.replace("a.institution_id=:school", "a.institution_id=s.institution_id") + """
                  UNION ALL
                  SELECT 1 FROM agreement_runtime.valid_memberships m JOIN evaluation_runtime.roles r
                    ON r.membership_id=m.id AND r.institution_id=m.institution_id
                  JOIN public.user_accounts u ON u.id=m.account_id AND u.active
                  WHERE m.institution_id=s.institution_id AND m.account_id=:actor
                    AND r.role='ADMIN_INSTITUCION' AND r.revoked_at IS NULL
                    AND r.valid_from<=statement_timestamp() AND (r.valid_until IS NULL OR r.valid_until>statement_timestamp()))
                ORDER BY i.id LIMIT 21
                """).param("actor", actor).param("after", after).query(School.class).list();
        return rows.size() <= 20 ? new Options(true, rows, null)
                : new Options(true, rows.subList(0, 20), rows.get(19).id());
    }

    public Overview overview(long school, long actor) {
        checkReader(school, actor);
        boolean representative = authority(school, actor) != null;
        return sql.sql("""
                SELECT %s, i.name,i.active,%s administrative_status,s.seats,q.used_bytes,s.trial_start,s.trial_end,
                       paid.starts_at,paid.ends_at,c.next_charge,c.provider_status,c.closed_at,
                       c.cancel_requested_at,c.checkout_url,c.provider_id,c.ref,c.actor_id,c.sent_at,c.first_charge_at,
                       s.trial_end>statement_timestamp() AS in_trial, (%s) courtesy_until,
                       EXISTS (SELECT 1 FROM subscription_runtime.invoice b JOIN subscription_runtime.contract prior
                           ON prior.ref=b.contract_ref WHERE prior.institution_id=s.institution_id
                           AND prior.provider_mode=:mode AND b.status='APPROVED' AND b.ends_at>statement_timestamp()) prepaid
                FROM subscription_runtime.school s JOIN subscription_runtime.plan p ON p.version=s.plan_version
                JOIN evaluation_runtime.institutions i ON i.id=s.institution_id
                JOIN evaluation_runtime.quotas q ON q.institution_id=s.institution_id
                LEFT JOIN LATERAL (%s ORDER BY b.ends_at DESC LIMIT 1) paid ON true
                LEFT JOIN LATERAL (SELECT * FROM subscription_runtime.contract WHERE institution_id=s.institution_id
                    AND provider_mode=:mode ORDER BY created_at DESC LIMIT 1) c ON true
                WHERE s.institution_id=:school
                """.formatted(COLUMNS, PLATFORM_ADMINISTRATIVE_STATUS, COURTESY.formatted("s.institution_id"), PAID.formatted("s.institution_id")))
                .param("school", school).param("mode", settings.mode().name()).query((rs, index) -> {
                    var trialStart = rs.getObject("trial_start", OffsetDateTime.class);
                    var trialEnd = rs.getObject("trial_end", OffsetDateTime.class);
                    var paidFrom = rs.getObject("starts_at", OffsetDateTime.class);
                    var paidUntil = rs.getObject("ends_at", OffsetDateTime.class);
                    var courtesyUntil = rs.getObject("courtesy_until", OffsetDateTime.class);
                    boolean closing = rs.getObject("cancel_requested_at") != null;
                    boolean closed = rs.getObject("closed_at") != null;
                    boolean active = rs.getBoolean("active");
                    boolean trial = rs.getBoolean("in_trial");
                    String provider = rs.getString("provider_status");
                    boolean prepared = trial && !closed && !closing && "authorized".equals(provider)
                            && rs.getObject("first_charge_at") != null;
                    String status = trialStart == null ? "AWAITING_ENABLEMENT" : prepared ? "PAYMENT_PREPARED" : trial ? "TRIAL"
                            : closed ? (paidUntil == null ? "EXPIRED" : "CANCELLED_PAID")
                            : closing ? "CANCELLATION_PENDING"
                            : paidUntil != null ? "PAID"
                            : "authorized".equals(provider) ? "AUTHORIZED_UNPAID"
                            : "paused".equals(provider) ? "RENEWAL_PAUSED"
                            : "pending".equals(provider) ? "CHECKOUT_PENDING"
                            : rs.getObject("sent_at") != null ? "VERIFYING"
                            : "EXPIRED";
                    String checkout = settings.paymentsEnabled() && "pending".equals(provider) && representative && active && !closing && rs.getLong("actor_id") == actor
                            ? rs.getString("checkout_url") : null;
                    boolean canContract = settings.paymentsEnabled() && representative && active && trialStart != null && !rs.getBoolean("prepaid")
                            && (closed || !closing && (rs.getObject("ref") == null || rs.getLong("actor_id") == actor
                                && (provider == null || "pending".equals(provider))));
                    return new Overview(settings.mode().name(), school, rs.getString("name"), active,
                            rs.getString("administrative_status"), settings.paymentsEnabled(), canContract,
                            settings.paymentsEnabled() && representative && !closed && !closing && rs.getObject("ref") != null, plan(rs), rs.getInt("seats"),
                            rs.getLong("used_bytes"), status, trialStart, trialEnd, courtesyUntil, paidFrom, paidUntil,
                            closing || closed ? null : rs.getObject("next_charge", OffsetDateTime.class), checkout);
                }).single();
    }

    public record PaymentMethod(String brand, String lastFour) {}
    public record Billing(String mode, boolean paymentsEnabled, long institutionId, String name, Plan plan, String state,
                          String detail, boolean paymentPrepared, OffsetDateTime trialStart, OffsetDateTime trialEnd,
                          OffsetDateTime firstChargeAt, OffsetDateTime nextCharge, BigDecimal nextAmount, String currency,
                          PaymentMethod paymentMethod, String lastRejection, String authorization,
                          OffsetDateTime paidUntil, OffsetDateTime courtesyUntil, boolean canPrepare, boolean canCancel,
                          boolean canChangeMethod, MethodChange methodChange, String checkoutUrl, int activeUsers,
                          long usedBytes, boolean administrativeActive, String administrativeStatus) {}
    public record InvoiceRow(long id, OffsetDateTime date, OffsetDateTime periodStart, OffsetDateTime periodEnd,
                             BigDecimal amount, String currency, String status, OffsetDateTime paidAt, String reference,
                             String rejectionCategory, String brand, String lastFour) {}
    public record InvoicePage(List<InvoiceRow> items, Long nextBefore) {}

    /**
     * Resumen de facturación del panel del colegio. Estados comerciales: TRIAL, PAYMENT_PREPARED, ACTIVE,
     * PAYMENT_FAILED, CANCELLATION_REQUESTED y EXPIRED; "detail" conserva el estado técnico de overview.
     */
    public Billing billing(long school, long actor) {
        var o = overview(school, actor);
        record Current(OffsetDateTime firstChargeAt, String providerStatus, boolean open, String lastStatus,
                       String lastRejection, String brand, String lastFour) {}
        var current = sql.sql("""
                SELECT c.first_charge_at,c.provider_status,c.closed_at IS NULL AND c.cancel_requested_at IS NULL open,
                    last.status last_status,last.rejection_category last_rejection,m.method_brand brand,m.card_last_four last_four
                FROM subscription_runtime.contract c
                LEFT JOIN LATERAL (SELECT status,rejection_category FROM subscription_runtime.invoice b WHERE b.contract_ref=c.ref
                    ORDER BY b.starts_at DESC,b.seq DESC LIMIT 1) last ON true
                LEFT JOIN LATERAL (SELECT method_brand,card_last_four FROM subscription_runtime.invoice b
                    WHERE b.contract_ref=c.ref AND b.method_brand IS NOT NULL ORDER BY b.seq DESC LIMIT 1) m ON true
                WHERE c.institution_id=:school AND c.provider_mode=:mode ORDER BY c.created_at DESC LIMIT 1
                """).param("school", school).param("mode", settings.mode().name())
                .query((rs, n) -> new Current(rs.getObject("first_charge_at", OffsetDateTime.class), rs.getString("provider_status"),
                        rs.getBoolean("open"), rs.getString("last_status"), rs.getString("last_rejection"), rs.getString("brand"),
                        rs.getString("last_four"))).optional().orElse(null);
        boolean covered = o.paidUntil() != null || o.courtesyUntil() != null;
        boolean failed = current != null && current.open() && "FAILED".equals(current.lastStatus());
        String state = switch (o.status()) {
            case "CANCELLATION_PENDING", "CANCELLED_PAID" -> "CANCELLATION_REQUESTED";
            default -> failed ? "PAYMENT_FAILED" : switch (o.status()) {
                case "PAYMENT_PREPARED" -> "PAYMENT_PREPARED";
                case "TRIAL", "AWAITING_ENABLEMENT" -> "TRIAL";
                default -> covered || "AUTHORIZED_UNPAID".equals(o.status()) ? "ACTIVE" : "EXPIRED";
            };
        };
        var method = current != null && current.brand() != null ? new PaymentMethod(current.brand(), current.lastFour()) : null;
        var change = openChange(school, actor);
        return new Billing(o.mode(), o.paymentsEnabled(), school, o.name(), o.plan(), state, o.status(),
                "PAYMENT_PREPARED".equals(o.status()), o.trialStart(), o.trialEnd(), current == null ? null : current.firstChargeAt(),
                o.nextCharge(), o.nextCharge() == null ? null : o.plan().monthlyAmount(), o.plan().currency(), method,
                failed ? current.lastRejection() : null, current != null && current.open() ? current.providerStatus() : null,
                o.paidUntil(), o.courtesyUntil(), o.canContract(), o.canCancel(),
                change == null && changeAllowed(school, actor), change, o.checkoutUrl(),
                o.activeUsers(), o.usedBytes(), o.administrativeActive(), o.administrativeStatus());
    }

    public InvoicePage invoices(long school, long actor, long before) {
        checkReader(school, actor);
        var rows = sql.sql("""
                SELECT b.seq id,b.starts_at date,b.starts_at period_start,b.ends_at period_end,
                    coalesce(b.amount,p.monthly_amount) amount,CAST(coalesce(b.currency,p.currency) AS text) currency,
                    CASE b.status WHEN 'APPROVED' THEN 'APPROVED' WHEN 'FAILED' THEN 'REJECTED'
                        WHEN 'REVERSED' THEN 'REFUNDED' ELSE 'PENDING' END status,
                    CASE WHEN b.status IN ('APPROVED','REVERSED') THEN b.approved_at END paid_at,
                    coalesce(b.payment_id,b.id) reference,
                    CASE WHEN b.status='FAILED' THEN b.rejection_category END rejection_category,
                    b.method_brand brand,CAST(b.card_last_four AS text) last_four
                FROM subscription_runtime.invoice b JOIN subscription_runtime.contract c ON c.ref=b.contract_ref
                JOIN subscription_runtime.plan p ON p.version=c.plan_version
                WHERE c.institution_id=:school AND c.provider_mode=:mode AND b.seq<:before
                ORDER BY b.seq DESC LIMIT 21
                """).param("school", school).param("mode", settings.mode().name()).param("before", before)
                .query(InvoiceRow.class).list();
        return rows.size() <= 20 ? new InvoicePage(rows, null) : new InvoicePage(rows.subList(0, 20), rows.get(19).id());
    }

    public List<Operation> history(long school, long actor, long before) {
        checkReader(school, actor);
        return sql.sql("""
                SELECT id,event,outcome,recorded_at FROM subscription_runtime.audit
                WHERE institution_id=:school AND id<:before ORDER BY id DESC LIMIT 20
                """).param("school", school).param("before", before).query(Operation.class).list();
    }

    @Transactional
    public void verifySchool(long school, long operator, String evidence) {
        enabled();
        lock(school);
        var inserted = sql.sql("""
                INSERT INTO subscription_runtime.school(institution_id,plan_version,verified_by,verification_ref,seats)
                SELECT i.id,p.version,:operator,:evidence,
                     (SELECT count(*) FROM evaluation_runtime.memberships m WHERE m.institution_id=i.id AND m.active)
                FROM evaluation_runtime.institutions i
                CROSS JOIN (SELECT * FROM subscription_runtime.plan ORDER BY version DESC LIMIT 1) p
                JOIN evaluation_runtime.quotas q ON q.institution_id=i.id AND q.used_bytes<=p.storage_bytes
                WHERE i.id=:school AND (SELECT count(*) FROM evaluation_runtime.memberships m
                    WHERE m.institution_id=i.id AND m.active)<=p.active_users
                ON CONFLICT DO NOTHING
                """).param("school", school).param("operator", operator).param("evidence", evidence).update();
        if (inserted == 0) throw error(HttpStatus.CONFLICT, "Institución ya verificada, inexistente o fuera de los límites del plan.");
        sql.sql("""
                UPDATE evaluation_runtime.quotas q SET max_bytes=p.storage_bytes
                FROM subscription_runtime.school s JOIN subscription_runtime.plan p ON p.version=s.plan_version
                WHERE q.institution_id=s.institution_id AND s.institution_id=:school
                """).param("school", school).update();
        audit(school, operator, null, "SCHOOL_VERIFIED", null);
        sql.sql("""
                SELECT subscription_runtime.start_trial(i.id,clock_timestamp()) FROM evaluation_runtime.institutions i
                WHERE i.id=:school AND i.active
                """).param("school", school).query(Boolean.class).optional();
    }

    @Transactional
    public void recordAuthority(long school, long actor, long operator, String evidence, OffsetDateTime until) {
        enabled();
        lock(school);
        var inserted = sql.sql("""
                INSERT INTO subscription_runtime.authority(institution_id,account_id,granted_by,evidence_ref,valid_until)
                SELECT :school,:actor,:operator,:evidence,:until
                WHERE :actor<>:operator AND EXISTS (SELECT 1 FROM subscription_runtime.school WHERE institution_id=:school)
                AND EXISTS (SELECT 1 FROM evaluation_runtime.memberships m
                    WHERE m.account_id=:actor AND m.institution_id=:school AND (CAST(:until AS timestamptz) IS NULL OR m.active))
                AND (CAST(:until AS timestamptz) IS NULL OR CAST(:until AS timestamptz)>statement_timestamp())
                """).param("school", school).param("actor", actor).param("operator", operator).param("evidence", evidence)
                .param("until", until, java.sql.Types.TIMESTAMP_WITH_TIMEZONE).update();
        if (inserted == 0) throw error(HttpStatus.CONFLICT, "No se puede registrar la facultad comercial indicada.");
        audit(school, operator, null, until == null ? "AUTHORITY_REVOKED" : "AUTHORITY_VERIFIED", null);
        if (until == null) {
            sql.sql("""
                    UPDATE subscription_runtime.contract SET cancel_requested_at=clock_timestamp(),reconcile_at=clock_timestamp()
                    WHERE institution_id=:school AND actor_id=:actor AND closed_at IS NULL AND cancel_requested_at IS NULL
                      AND (provider_status IS NULL OR provider_status='pending')
                    """).param("school", school).param("actor", actor).update();
            sql.sql("""
                    UPDATE subscription_runtime.method_change SET cancel_requested_at=clock_timestamp(),reconcile_at=clock_timestamp(),
                        outcome='WITHDRAWN'
                    WHERE institution_id=:school AND actor_id=:actor AND closed_at IS NULL AND cancel_requested_at IS NULL
                    """).param("school", school).param("actor", actor).update();
        }
    }

    @Transactional
    public void recordPrincipalAuthority(long school, long account, long operator, String reference, OffsetDateTime expiry) {
        enabled();
        lock(school);
        sql.sql("""
                INSERT INTO subscription_runtime.authority(institution_id,account_id,granted_by,evidence_ref,valid_until,indefinite)
                VALUES (:school,:account,:operator,:reference,:expiry,CAST(:expiry AS timestamptz) IS NULL)
                """).param("school", school).param("account", account).param("operator", operator)
                .param("reference", reference).param("expiry", expiry, java.sql.Types.TIMESTAMP_WITH_TIMEZONE).update();
        audit(school, operator, null, "AUTHORITY_VERIFIED", null);
    }

    public static final String PLATFORM_ADMINISTRATIVE_STATUS = """
        CASE WHEN i.active THEN 'ENABLED'
             WHEN s.trial_start IS NOT NULL OR EXISTS (
                 SELECT 1 FROM administration_runtime.changes a
                 WHERE a.institution_id=i.id AND a.action='INSTITUTION_SUSPENDED')
             THEN 'SUSPENDED' ELSE 'PENDING' END
        """;

    public record PlatformAccess(String name, String administrativeStatus, String term,
                                 OffsetDateTime courtesyUntil, OffsetDateTime nextCourtesyStart) {}

    public PlatformAccess platformAccess(long school) {
        enabled();
        return sql.sql("""
                SELECT i.name,%s administrative_status,
                    CASE WHEN s.trial_end>statement_timestamp() THEN 'TRIAL'
                         WHEN EXISTS (%s) OR EXISTS (%s) THEN 'PAID'
                         WHEN active_courtesy.until IS NOT NULL THEN 'COURTESY'
                         ELSE 'NONE' END term, active_courtesy.until courtesy_until,
                    (SELECT min(starts_at) FROM subscription_runtime.current_courtesy
                     WHERE institution_id=i.id AND action<>'WITHDRAW'
                       AND starts_at>statement_timestamp()) next_courtesy_start
                FROM evaluation_runtime.institutions i
                LEFT JOIN subscription_runtime.school s ON s.institution_id=i.id
                CROSS JOIN LATERAL (SELECT (%s) until) active_courtesy
                WHERE i.id=:school
                """.formatted(PLATFORM_ADMINISTRATIVE_STATUS, PAID.formatted("i.id"), BRIDGE.formatted("i.id"), COURTESY.formatted("i.id")))
                .param("school", school).param("mode", settings.mode().name()).query(PlatformAccess.class).single();
    }

    @Transactional
    public Contract reserve(long school, long actor) {
        enabled();
        lock(school);
        long authority = requireAuthority(school, actor);
        if (!agreements.mayActivateInstitution(school) || agreements.requiredOutstanding(actor, school)) {
            throw error(HttpStatus.FORBIDDEN, "Revise las condiciones institucionales vigentes antes de contratar.");
        }
        if (!sql.sql("""
                SELECT EXISTS (SELECT 1 FROM subscription_runtime.school s JOIN evaluation_runtime.institutions i
                    ON i.id=s.institution_id WHERE i.active AND s.institution_id=:school AND s.trial_start IS NOT NULL)
                """).param("school", school).query(Boolean.class).single()) {
            throw error(HttpStatus.CONFLICT, "La contratación se habilita cuando la institución activa inicia su prueba.");
        }
        var existing = open(school);
        if (existing != null) {
            if (!existing.mode().equals(settings.mode().name())) throw error(HttpStatus.CONFLICT, "Hay una operación en otro entorno.");
            if (existing.actorId() != actor && (existing.status() == null || "pending".equals(existing.status()))) {
                throw error(HttpStatus.CONFLICT, "Otro representante inició la autorización. Solicite cancelar esa operación.");
            }
            return existing;
        }
        if (sql.sql("""
                SELECT EXISTS(SELECT 1 FROM subscription_runtime.invoice b JOIN subscription_runtime.contract c
                    ON c.ref=b.contract_ref WHERE c.institution_id=:school AND c.provider_mode=:mode
                    AND b.status='APPROVED' AND b.ends_at>statement_timestamp())
                """).param("school", school).param("mode", settings.mode().name()).query(Boolean.class).single()) {
            throw error(HttpStatus.CONFLICT, "Hay un período pagado pendiente de consumo.");
        }
        var ref = sql.sql("""
                INSERT INTO subscription_runtime.contract(institution_id,plan_version,actor_id,authority_id,provider_mode,first_charge_at)
                SELECT :school,plan_version,:actor,:authority,:mode,
                       CASE WHEN trial_end>clock_timestamp()+interval '1 hour' THEN trial_end END
                FROM subscription_runtime.school WHERE institution_id=:school
                RETURNING ref
                """).param("school", school).param("actor", actor).param("authority", authority)
                .param("mode", settings.mode().name()).query(UUID.class).single();
        audit(school, actor, ref, "CHECKOUT_REQUESTED", null);
        return contract(ref);
    }

    @Transactional
    public void requestCancellation(long school, long actor) {
        enabled();
        lock(school);
        requireAuthority(school, actor);
        var current = open(school);
        if (current == null || current.cancelAt() != null) return;
        if (!current.mode().equals(settings.mode().name())) throw error(HttpStatus.CONFLICT, "Hay una operación en otro entorno.");
        sql.sql("""
                UPDATE subscription_runtime.contract SET cancel_requested_at=clock_timestamp(),reconcile_at=clock_timestamp()
                WHERE ref=:ref
                """).param("ref", current.ref()).update();
        audit(school, actor, current.ref(), "CANCELLATION_REQUESTED", null);
        withdrawChange(school, actor, "WITHDRAWN");
    }

    @Transactional
    boolean claimCreation(Contract contract) {
        lock(contract.institutionId());
        if (authority(contract.institutionId(), contract.actorId()) == null
                || !agreements.mayActivateInstitution(contract.institutionId())
                || agreements.requiredOutstanding(contract.actorId(), contract.institutionId())) return false;
        return sql.sql("""
                UPDATE subscription_runtime.contract SET sent_at=clock_timestamp(),reconcile_at=clock_timestamp()+interval '30 seconds'
                WHERE ref=:ref AND sent_at IS NULL AND cancel_requested_at IS NULL AND closed_at IS NULL
                  AND EXISTS (SELECT 1 FROM evaluation_runtime.institutions i WHERE i.id=institution_id AND i.active)
                """).param("ref", contract.ref()).update() == 1;
    }

    @Transactional
    void observeContract(Contract contract, String id, String status, OffsetDateTime version, String checkout, OffsetDateTime next,
                         Long payer) {
        lock(contract.institutionId());
        var previous = contract(contract.ref());
        // Contratos anteriores a v3: el pagador ya verificado se completa una vez aunque la versión remota no cambie.
        sql.sql("""
                UPDATE subscription_runtime.contract SET provider_payer=CAST(:payer AS bigint)
                WHERE ref=:ref AND provider_id=:id AND provider_payer IS NULL AND CAST(:payer AS bigint) IS NOT NULL
                """).param("ref", contract.ref()).param("id", id).param("payer", payer, java.sql.Types.BIGINT).update();
        int updated = sql.sql("""
                UPDATE subscription_runtime.contract SET provider_id=:id,provider_status=:status,provider_modified=:version,
                    provider_payer=coalesce(provider_payer,CAST(:payer AS bigint)),
                    checkout_url=:checkout,next_charge=:next,closed_at=CASE WHEN :status='cancelled' THEN
                        coalesce(closed_at,clock_timestamp()) ELSE closed_at END
                WHERE ref=:ref AND (provider_id IS NULL OR provider_id=:id)
                  AND (provider_modified IS NULL OR provider_modified<:version OR
                      (provider_modified=:version AND :status='cancelled' AND provider_status<>'cancelled'))
                  AND (closed_at IS NULL OR :status='cancelled')
                """).param("ref", contract.ref()).param("id", id).param("status", status).param("version", version)
                .param("checkout", checkout).param("next", next, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("payer", payer, java.sql.Types.BIGINT).update();
        if (updated != 0 && !status.equals(previous.status())) {
            audit(contract.institutionId(), null, contract.ref(), "RECURRENCE_STATE", status);
        }
    }

    /** El proveedor no respetó la fecha del primer cobro: se cancela la autorización sin exponer su checkout. */
    @Transactional
    void rejectFirstCharge(Contract contract) {
        lock(contract.institutionId());
        if (sql.sql("""
                UPDATE subscription_runtime.contract SET cancel_requested_at=clock_timestamp(),reconcile_at=clock_timestamp(),
                    checkout_url=NULL
                WHERE ref=:ref AND cancel_requested_at IS NULL AND closed_at IS NULL
                """).param("ref", contract.ref()).update() != 0) {
            audit(contract.institutionId(), null, contract.ref(), "FIRST_CHARGE_MISMATCH", null);
        }
    }

    @Transactional
    void closeUnsent(Contract contract) {
        lock(contract.institutionId());
        if (sql.sql("""
                UPDATE subscription_runtime.contract SET closed_at=clock_timestamp()
                WHERE ref=:ref AND sent_at IS NULL AND closed_at IS NULL AND cancel_requested_at IS NOT NULL
                """).param("ref", contract.ref()).update() != 0) {
            audit(contract.institutionId(), null, contract.ref(), "CHECKOUT_WITHDRAWN", null);
        }
    }

    /** Datos de facturación verificados de un cobro: solo marca y últimos 4 enmascarados. */
    record Charge(BigDecimal amount, String currency, String brand, String lastFour, String rejection) {}

    @Transactional
    void observeInvoice(Contract contract, String invoice, String payment, String status, OffsetDateTime version,
                        OffsetDateTime from, OffsetDateTime until, OffsetDateTime approved, Charge charge) {
        lock(contract.institutionId());
        var previous = sql.sql("SELECT status FROM subscription_runtime.invoice WHERE id=:id")
                .param("id", invoice).query(String.class).optional();
        int changed = sql.sql("""
                INSERT INTO subscription_runtime.invoice(id,contract_ref,payment_id,status,observed_version,starts_at,ends_at,approved_at,
                    amount,currency,method_brand,card_last_four,rejection_category)
                VALUES (:id,:ref,:payment,:status,:version,:start,:end,:approved,:amount,:currency,:brand,:lastFour,:rejection)
                ON CONFLICT(id) DO UPDATE SET payment_id=EXCLUDED.payment_id,status=EXCLUDED.status,
                    observed_version=EXCLUDED.observed_version,approved_at=EXCLUDED.approved_at,
                    amount=coalesce(invoice.amount,EXCLUDED.amount),currency=coalesce(invoice.currency,EXCLUDED.currency),
                    method_brand=CASE WHEN EXCLUDED.payment_id IS DISTINCT FROM invoice.payment_id THEN EXCLUDED.method_brand
                        ELSE coalesce(invoice.method_brand,EXCLUDED.method_brand) END,
                    card_last_four=CASE WHEN EXCLUDED.payment_id IS DISTINCT FROM invoice.payment_id THEN EXCLUDED.card_last_four
                        ELSE coalesce(invoice.card_last_four,EXCLUDED.card_last_four) END,
                    rejection_category=EXCLUDED.rejection_category
                WHERE invoice.contract_ref=EXCLUDED.contract_ref
                  AND (invoice.observed_version<EXCLUDED.observed_version OR
                    (invoice.observed_version=EXCLUDED.observed_version AND EXCLUDED.status='REVERSED' AND invoice.status<>'REVERSED'))
                  AND (invoice.status NOT IN ('APPROVED','REVERSED') OR
                    (invoice.status='APPROVED' AND EXCLUDED.status IN ('APPROVED','REVERSED')
                    AND invoice.payment_id=EXCLUDED.payment_id))
                """).param("id", invoice).param("ref", contract.ref()).param("payment", payment)
                .param("status", status).param("version", version).param("start", from).param("end", until)
                .param("approved", approved, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("amount", charge.amount()).param("currency", charge.currency())
                .param("brand", charge.brand(), java.sql.Types.VARCHAR).param("lastFour", charge.lastFour(), java.sql.Types.CHAR)
                .param("rejection", charge.rejection(), java.sql.Types.VARCHAR).update();
        // Facturas anteriores a v3 (u observaciones repetidas): se completan solo los datos que falten, sin tocar el estado.
        sql.sql("""
                UPDATE subscription_runtime.invoice SET amount=coalesce(amount,:amount),currency=coalesce(currency,:currency),
                    method_brand=coalesce(method_brand,CAST(:brand AS text)),
                    card_last_four=coalesce(card_last_four,CAST(:lastFour AS char(4))),
                    rejection_category=coalesce(rejection_category,CASE WHEN status='FAILED' THEN CAST(:rejection AS text) END)
                WHERE id=:id AND contract_ref=:ref AND payment_id IS NOT DISTINCT FROM CAST(:payment AS text) AND status=:status
                  AND (amount IS NULL OR currency IS NULL OR method_brand IS NULL AND CAST(:brand AS text) IS NOT NULL
                    OR card_last_four IS NULL AND CAST(:lastFour AS char(4)) IS NOT NULL
                    OR status='FAILED' AND rejection_category IS NULL AND CAST(:rejection AS text) IS NOT NULL)
                """).param("id", invoice).param("ref", contract.ref()).param("payment", payment, java.sql.Types.VARCHAR)
                .param("status", status).param("amount", charge.amount()).param("currency", charge.currency())
                .param("brand", charge.brand(), java.sql.Types.VARCHAR).param("lastFour", charge.lastFour(), java.sql.Types.CHAR)
                .param("rejection", charge.rejection(), java.sql.Types.VARCHAR).update();
        if (changed != 0 && !previous.orElse("").equals(status)) {
            audit(contract.institutionId(), null, contract.ref(), "PAYMENT_STATE", status);
        }
    }

    void notice(String kind, String resource, String requestId) {
        sql.sql("""
                INSERT INTO subscription_runtime.inbox(kind,resource,request_id)
                VALUES (:kind,:resource,:request) ON CONFLICT DO NOTHING
                """).param("kind", kind).param("resource", resource).param("request", requestId).update();
    }

    List<Notice> dueNotices() {
        return sql.sql("""
                WITH due AS (SELECT kind,resource,request_id FROM subscription_runtime.inbox
                  WHERE processed_at IS NULL AND available_at<=clock_timestamp()
                  ORDER BY available_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                UPDATE subscription_runtime.inbox n SET available_at=clock_timestamp()+interval '8 minutes',attempts=n.attempts+1
                FROM due WHERE (n.kind,n.resource,n.request_id)=(due.kind,due.resource,due.request_id)
                RETURNING n.kind,n.resource,n.request_id,n.attempts
                """).query(Notice.class).list();
    }

    void noticeResult(Notice notice, boolean done) {
        sql.sql("""
                UPDATE subscription_runtime.inbox SET processed_at=CASE WHEN :done THEN clock_timestamp() END,
                    available_at=clock_timestamp()+make_interval(mins=>least(720,1<<least(attempts,10)))
                WHERE (kind,resource,request_id)=(:kind,:resource,:request) AND attempts=:attempts
                """).param("kind", notice.kind()).param("resource", notice.resource()).param("request", notice.requestId())
                .param("attempts", notice.attempts()).param("done", done).update();
    }

    List<Contract> dueContracts() {
        return sql.sql("""
                WITH due AS (SELECT ref FROM subscription_runtime.contract
                    WHERE (closed_at IS NULL OR provider_id IS NOT NULL AND closed_at>clock_timestamp()-interval '35 days')
                      AND provider_mode=:mode AND reconcile_at<=clock_timestamp()
                      AND (sent_at IS NOT NULL OR cancel_requested_at IS NOT NULL)
                    ORDER BY reconcile_at LIMIT 1 FOR UPDATE SKIP LOCKED),
                claimed AS (UPDATE subscription_runtime.contract c SET attempts=c.attempts+1,
                    reconcile_at=clock_timestamp()+interval '8 minutes' FROM due WHERE c.ref=due.ref RETURNING c.*)
                """ + CONTRACT.replace("subscription_runtime.contract c", "claimed c"))
                .param("mode", settings.mode().name()).query(SubscriptionLedger::contract).list();
    }

    void reconciliationResult(Contract contract, boolean done) {
        sql.sql("""
                UPDATE subscription_runtime.contract SET attempts=CASE WHEN :done THEN 0 ELSE attempts END,
                    reconcile_at=clock_timestamp()+make_interval(mins=>CASE WHEN :done THEN 1440 ELSE
                        least(720,1<<least(attempts,10)) END)
                WHERE ref=:ref AND attempts=:attempts
                  AND cancel_requested_at IS NOT DISTINCT FROM CAST(:claimedCancellation AS timestamptz)
                """).param("ref", contract.ref()).param("done", done).param("attempts", contract.attempts())
                .param("claimedCancellation", contract.cancelAt(), java.sql.Types.TIMESTAMP_WITH_TIMEZONE).update();
    }

    public boolean allowsPayments() { return settings.paymentsEnabled(); }

    /** En LIVE, el pagador es el correo de la cuenta del administrador que contrata (Mercado Pago lo exige). */
    String payerEmail(long actor) {
        if (!settings.live()) return settings.buyerEmail();
        String email = sql.sql("SELECT coalesce(email,'') FROM public.user_accounts WHERE id=:actor AND active")
                .param("actor", actor).query(String.class).optional().orElse("");
        if (!email.matches("[^\\s@]{1,64}@[^\\s@]{1,190}\\.[^\\s@]{2,63}")) {
            throw error(HttpStatus.CONFLICT, "Registra un correo electrónico válido en tu cuenta antes de preparar el pago.");
        }
        return email;
    }

    public boolean blocked(long school) {
        if (!settings.enabled()) return false;
        return sql.sql("""
                SELECT EXISTS(SELECT 1 FROM subscription_runtime.school s WHERE s.institution_id=:school
                    AND (s.trial_end IS NULL OR s.trial_end<=statement_timestamp())
                    AND (%s) IS NULL AND NOT EXISTS (%s) AND NOT EXISTS (%s))
                """.formatted(COURTESY.formatted("s.institution_id"), PAID.formatted("s.institution_id"),
                        BRIDGE.formatted("s.institution_id")))
                .param("school", school).param("mode", settings.mode().name()).query(Boolean.class).single();
    }

    void audit(long school, Long actor, UUID ref, String event, String outcome) {
        sql.sql("""
                INSERT INTO subscription_runtime.audit(institution_id,actor_id,contract_ref,event,outcome)
                VALUES (:school,:actor,:ref,:event,:outcome)
                """).param("school", school).param("actor", actor).param("ref", ref).param("event", event)
                .param("outcome", outcome).update();
    }

    Contract contract(UUID ref) {
        return sql.sql(CONTRACT + " WHERE c.ref=:ref AND c.provider_mode=:mode")
                .param("ref", ref).param("mode", settings.mode().name()).query(SubscriptionLedger::contract).optional().orElse(null);
    }

    private Contract open(long school) {
        return sql.sql(CONTRACT + " WHERE c.institution_id=:school AND c.closed_at IS NULL")
                .param("school", school).query(SubscriptionLedger::contract).optional().orElse(null);
    }

    private void checkReader(long school, long actor) {
        enabled();
        if (authority(school, actor) != null) return;
        if (!sql.sql("""
                SELECT EXISTS (SELECT 1 FROM subscription_runtime.school s JOIN agreement_runtime.valid_memberships m
                  ON m.institution_id=s.institution_id JOIN evaluation_runtime.roles r ON r.membership_id=m.id
                JOIN public.user_accounts u ON u.id=m.account_id AND u.active
                WHERE s.institution_id=:school AND m.account_id=:actor AND r.role='ADMIN_INSTITUCION'
                  AND r.revoked_at IS NULL AND r.valid_from<=statement_timestamp()
                  AND (r.valid_until IS NULL OR r.valid_until>statement_timestamp()))
                """).param("school", school).param("actor", actor).query(Boolean.class).single()) {
            throw error(HttpStatus.NOT_FOUND, "No existe una suscripción institucional accesible.");
        }
    }

    Long authority(long school, long actor) {
        return sql.sql(AUTHORITY).param("school", school).param("actor", actor).query(Long.class).optional().orElse(null);
    }

    private long requireAuthority(long school, long actor) {
        Long id = authority(school, actor);
        if (id == null) throw error(HttpStatus.FORBIDDEN, "Se requiere representación comercial verificada.");
        return id;
    }

    private void lock(long school) {
        sql.sql("SELECT pg_advisory_xact_lock(evaluation_runtime.institution_lock(:school))")
                .param("school", school).query((rs, n) -> true).single();
    }

    record PlatformCourtesy(long id, UUID grantId, long institutionId, String school, String status,
                            OffsetDateTime startsAt, OffsetDateTime endsAt, String reason) {}
    record CourtesyHistory(String action, OffsetDateTime startsAt, OffsetDateTime endsAt,
                           String reason, OffsetDateTime recordedAt) {}
    record CourtesyPage(List<PlatformCourtesy> items, Long nextBefore) {}
    enum CourtesyStatus { ACTIVE, SCHEDULED, EXPIRED, WITHDRAWN }

    CourtesyPage platformCourtesies(String search, CourtesyStatus status, long before, int limit) {
        enabled();
        if (before<1 || limit<1 || limit>40 || search.length()>120) {
            throw error(HttpStatus.BAD_REQUEST, "Revisa los filtros de cortesía.");
        }
        var rows = sql.sql("""
            SELECT * FROM (
              SELECT c.id,c.grant_id,c.institution_id,i.name school,c.starts_at,c.ends_at,c.reason,
                  CASE WHEN c.action='WITHDRAW' THEN 'WITHDRAWN'
                       WHEN c.starts_at>statement_timestamp() THEN 'SCHEDULED'
                       WHEN c.ends_at<=statement_timestamp() THEN 'EXPIRED' ELSE 'ACTIVE' END status
              FROM subscription_runtime.current_courtesy c
              JOIN evaluation_runtime.institutions i ON i.id=c.institution_id
              WHERE strpos(lower(i.name),lower(:search))>0 AND c.id<:before
            ) visible WHERE (:status='' OR status=:status) ORDER BY id DESC LIMIT :limit
            """).param("search",search.strip()).param("before",before).param("status",status==null?"":status.name())
                .param("limit",limit+1).query(PlatformCourtesy.class).list();
        return rows.size()<=limit ? new CourtesyPage(rows,null)
                : new CourtesyPage(rows.subList(0,limit),rows.get(limit-1).id());
    }

    record PlatformCourtesyResult(PlatformCourtesy current, PlatformAccess access) {}

    @Transactional
    public PlatformCourtesyResult savePlatformCourtesy(long school, long actor, CourtesyCommand command) {
        Courtesy receipt = courtesy(school,actor,command);
        var current = sql.sql("""
            SELECT c.id,c.grant_id,c.institution_id,i.name school,c.starts_at,c.ends_at,c.reason,
                  CASE WHEN c.action='WITHDRAW' THEN 'WITHDRAWN'
                       WHEN c.starts_at>statement_timestamp() THEN 'SCHEDULED'
                       WHEN c.ends_at<=statement_timestamp() THEN 'EXPIRED' ELSE 'ACTIVE' END status
            FROM subscription_runtime.current_courtesy c JOIN evaluation_runtime.institutions i ON i.id=c.institution_id
            WHERE c.institution_id=:school AND c.grant_id=:grant
            """).param("school",school).param("grant",receipt.grantId()).query(PlatformCourtesy.class).single();
        return new PlatformCourtesyResult(current,platformAccess(school));
    }

    List<CourtesyHistory> courtesyHistory(long school, UUID grant) {
        enabled();
        return sql.sql("""
            SELECT action,starts_at,ends_at,reason,recorded_at FROM subscription_runtime.courtesy
            WHERE institution_id=:school AND grant_id=:grant ORDER BY id DESC LIMIT 100
            """).param("school",school).param("grant",grant).query(CourtesyHistory.class).list();
    }

    List<Courtesy> courtesies(long school, long before) {
        return sql.sql("""
                SELECT id,grant_id,actor_id,action,starts_at,ends_at,reason,recorded_at
                FROM subscription_runtime.courtesy WHERE institution_id=:school AND id<:before
                ORDER BY id DESC LIMIT 21
                """).param("school", school).param("before", before).query(Courtesy.class).list();
    }

    @Transactional
    public Courtesy courtesy(long school, long operator, CourtesyCommand command) {
        enabled();
        lock(school);
        if (!sql.sql("""
                SELECT EXISTS (SELECT 1 FROM administration_runtime.platform_authority p
                    JOIN public.user_accounts u ON u.id=p.account_id
                    WHERE u.id=:actor AND u.active AND u.role='ADMINISTRADOR')
                """).param("actor", operator).query(Boolean.class).single()) {
            throw error(HttpStatus.FORBIDDEN, "Se requiere un operador de plataforma.");
        }
        if (command.operationId() == null || command.action() == null || command.reason() == null
                || command.reason().isBlank() || command.reason().length() > 500) {
            throw error(HttpStatus.BAD_REQUEST, "Indica una operación y el motivo de la cortesía.");
        }
        String action = command.action();
        boolean grant = action.equals("GRANT");
        boolean withdraw = action.equals("WITHDRAW");
        if ((!grant && !withdraw && !action.equals("EXTEND")) || grant != (command.grantId() == null)
                || grant != (command.startsAt() != null) || withdraw && command.endsAt() != null
                || action.equals("EXTEND") && command.endsAt() == null) {
            throw error(HttpStatus.BAD_REQUEST, "Los datos de la cortesía no corresponden a la operación.");
        }
        sql.sql("SELECT pg_advisory_xact_lock(hashtextextended('chemical-lab/courtesy/'||CAST(:operation AS text),0))")
                .param("operation", command.operationId()).query((rs, n) -> true).single();
        UUID grantId = grant ? command.operationId() : command.grantId();
        String reason = command.reason().strip();
        var ends = command.endsAt();
        if (grant && ends == null) {
            var lima = java.time.ZoneId.of("America/Lima");
            ends = command.startsAt().atZoneSameInstant(lima).plusMonths(1).toOffsetDateTime();
        }
        var replay = sql.sql("""
                SELECT id,grant_id,actor_id,action,starts_at,ends_at,reason,recorded_at,
                  institution_id=:school AND actor_id=:actor AND grant_id=:grant AND action=:action
                  AND reason=:reason
                  AND (NOT :granting OR starts_at=CAST(:starts AS timestamptz))
                  AND (CAST(:ends AS timestamptz) IS NULL OR ends_at=CAST(:ends AS timestamptz)) matches
                FROM subscription_runtime.courtesy WHERE operation_id=:operation
                """).param("school", school).param("actor", operator).param("grant", grantId)
                .param("action", action).param("reason", reason).param("granting", grant)
                .param("starts", command.startsAt(), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("ends", ends, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("operation", command.operationId()).query((rs, n) -> {
                    if (!rs.getBoolean("matches")) throw error(HttpStatus.CONFLICT, "La operación ya fue usada.");
                    return new Courtesy(rs.getLong("id"), rs.getObject("grant_id", UUID.class), rs.getLong("actor_id"),
                            rs.getString("action"), rs.getObject("starts_at", OffsetDateTime.class),
                            rs.getObject("ends_at", OffsetDateTime.class), rs.getString("reason"),
                            rs.getObject("recorded_at", OffsetDateTime.class));
                }).optional();
        if (replay.isPresent()) return replay.get();
        if (!sql.sql("SELECT EXISTS(SELECT 1 FROM subscription_runtime.school WHERE institution_id=:school)")
                .param("school", school).query(Boolean.class).single()) {
            throw error(HttpStatus.CONFLICT, "Verifica el colegio antes de conceder una cortesía.");
        }
        var starts = command.startsAt();
        if (!grant) {
            var current = sql.sql("""
                    SELECT id,grant_id,actor_id,action,starts_at,ends_at,reason,recorded_at
                    FROM subscription_runtime.current_courtesy
                    WHERE institution_id=:school AND grant_id=:grant AND action<>'WITHDRAW'
                      AND ends_at>statement_timestamp()
                    """).param("school", school).param("grant", grantId).query(Courtesy.class).optional()
                    .orElseThrow(() -> error(HttpStatus.CONFLICT, "La cortesía ya venció o fue retirada."));
            starts = current.startsAt();
            if (withdraw) ends = current.endsAt();
            else if (!ends.isAfter(current.endsAt())) throw error(HttpStatus.BAD_REQUEST, "Indica un vencimiento posterior.");
        }
        if (!ends.isAfter(starts) || !ends.isAfter(OffsetDateTime.now())) {
            throw error(HttpStatus.BAD_REQUEST, "Indica un vencimiento futuro y posterior al inicio.");
        }
        var result = sql.sql("""
                INSERT INTO subscription_runtime.courtesy(operation_id,grant_id,institution_id,actor_id,action,
                    starts_at,ends_at,reason)
                VALUES (:operation,:grant,:school,:actor,:action,:starts,:ends,:reason)
                RETURNING id,grant_id,actor_id,action,starts_at,ends_at,reason,recorded_at
                """).param("operation", command.operationId()).param("grant", grantId).param("school", school)
                .param("actor", operator).param("action", action).param("starts", starts).param("ends", ends)
                .param("reason", reason).query(Courtesy.class).single();
        audit(school, operator, null, "COURTESY_" + action, Long.toString(result.id()));
        return result;
    }

    void paymentsEnabled() {
        if (!settings.paymentsEnabled()) throw error(HttpStatus.NOT_FOUND, "Cobros deshabilitados.");
    }

    void enabled() {
        if (!settings.enabled()) throw error(HttpStatus.NOT_FOUND, "Suscripciones deshabilitadas.");
    }

    static ResponseStatusException error(HttpStatus status, String text) { return new ResponseStatusException(status, text); }

    private static Plan plan(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Plan(rs.getInt("version"), rs.getString("plan_name"), rs.getString("currency").trim(),
                rs.getBigDecimal("monthly_amount"), rs.getInt("active_users"), rs.getLong("storage_bytes"));
    }

    private static Contract contract(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Contract(rs.getObject("ref", UUID.class), rs.getLong("institution_id"), rs.getLong("actor_id"),
                rs.getLong("authority_id"), rs.getString("provider_mode"), rs.getString("provider_id"),
                rs.getString("provider_status"), rs.getObject("sent_at", OffsetDateTime.class),
                rs.getObject("cancel_requested_at", OffsetDateTime.class), rs.getObject("closed_at", OffsetDateTime.class),
                rs.getInt("attempts"), plan(rs), rs.getObject("first_charge_at", OffsetDateTime.class),
                rs.getObject("provider_payer", Long.class), rs.getObject("replaces", UUID.class), false);
    }

    private static Contract change(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Contract(rs.getObject("ref", UUID.class), rs.getLong("institution_id"), rs.getLong("actor_id"),
                rs.getLong("authority_id"), rs.getString("provider_mode"), rs.getString("provider_id"),
                rs.getString("provider_status"), rs.getObject("sent_at", OffsetDateTime.class),
                rs.getObject("cancel_requested_at", OffsetDateTime.class), rs.getObject("closed_at", OffsetDateTime.class),
                rs.getInt("attempts"), plan(rs), rs.getObject("first_charge_at", OffsetDateTime.class),
                rs.getObject("provider_payer", Long.class), rs.getObject("contract_ref", UUID.class), true);
    }

    // ---- Cambio de método de pago (subscriptions-v3, sección 5) ----

    private static final String CHANGE = """
            SELECT m.*, %s FROM subscription_runtime.method_change m JOIN subscription_runtime.plan p ON p.version=m.plan_version
            """.formatted(COLUMNS);
    /** Margen mínimo antes del próximo cobro: para pedir el cambio, y para activarlo sin riesgo de doble cobro. */
    static final java.time.Duration CHANGE_REQUEST_MARGIN = java.time.Duration.ofHours(72);
    static final java.time.Duration CHANGE_ACTIVATION_MARGIN = java.time.Duration.ofHours(24);

    public record MethodChange(String status, OffsetDateTime requestedAt, OffsetDateTime firstChargeAt, String checkoutUrl,
                               boolean cancelRequested) {}

    Contract change(UUID ref) {
        return sql.sql(CHANGE + " WHERE m.ref=:ref AND m.provider_mode=:mode")
                .param("ref", ref).param("mode", settings.mode().name()).query(SubscriptionLedger::change).optional().orElse(null);
    }

    /** Puede cambiar el método quien tiene autoridad, sobre un contrato autorizado y con margen hasta el próximo cobro. */
    private boolean changeAllowed(long school, long actor) {
        return settings.paymentsEnabled() && authority(school, actor) != null && sql.sql("""
                SELECT EXISTS (SELECT 1 FROM subscription_runtime.contract c JOIN evaluation_runtime.institutions i ON i.id=c.institution_id
                    WHERE c.institution_id=:school AND c.provider_mode=:mode AND i.active AND c.closed_at IS NULL
                      AND c.cancel_requested_at IS NULL AND c.provider_status='authorized'
                      AND c.next_charge>clock_timestamp()+make_interval(hours=>:margin))
                """).param("school", school).param("mode", settings.mode().name())
                .param("margin", (int) CHANGE_REQUEST_MARGIN.toHours()).query(Boolean.class).single();
    }

    MethodChange openChange(long school, long actor) {
        return sql.sql("""
                SELECT provider_status,created_at,first_charge_at,checkout_url,actor_id,cancel_requested_at
                FROM subscription_runtime.method_change WHERE institution_id=:school AND provider_mode=:mode AND closed_at IS NULL
                """).param("school", school).param("mode", settings.mode().name()).query((rs, n) -> new MethodChange(
                        rs.getString("provider_status"), rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("first_charge_at", OffsetDateTime.class),
                        "pending".equals(rs.getString("provider_status")) && rs.getLong("actor_id") == actor
                                && rs.getObject("cancel_requested_at") == null && settings.paymentsEnabled()
                                ? rs.getString("checkout_url") : null,
                        rs.getObject("cancel_requested_at") != null)).optional().orElse(null);
    }

    @Transactional
    public Contract requestMethodChange(long school, long actor) {
        enabled();
        lock(school);
        long authority = requireAuthority(school, actor);
        if (!agreements.mayActivateInstitution(school) || agreements.requiredOutstanding(actor, school)) {
            throw error(HttpStatus.FORBIDDEN, "Revise las condiciones institucionales vigentes antes de continuar.");
        }
        var existing = sql.sql(CHANGE + " WHERE m.institution_id=:school AND m.closed_at IS NULL")
                .param("school", school).query(SubscriptionLedger::change).optional().orElse(null);
        if (existing != null) {
            if (!existing.mode().equals(settings.mode().name())) throw error(HttpStatus.CONFLICT, "Hay una operación en otro entorno.");
            if (existing.actorId() != actor || existing.cancelAt() != null) {
                throw error(HttpStatus.CONFLICT, "Ya hay un cambio de método de pago en curso.");
            }
            return existing;
        }
        if (!changeAllowed(school, actor)) {
            throw error(HttpStatus.CONFLICT, "El método de pago se puede cambiar con una suscripción autorizada y al menos 3 días antes del próximo cobro.");
        }
        var ref = sql.sql("""
                INSERT INTO subscription_runtime.method_change(contract_ref,institution_id,plan_version,actor_id,authority_id,
                    provider_mode,first_charge_at)
                SELECT ref,institution_id,plan_version,:actor,:authority,provider_mode,next_charge
                FROM subscription_runtime.contract WHERE institution_id=:school AND closed_at IS NULL
                RETURNING ref
                """).param("school", school).param("actor", actor).param("authority", authority).query(UUID.class).single();
        audit(school, actor, null, "METHOD_CHANGE_REQUESTED", null);
        return change(ref);
    }

    @Transactional
    public void cancelMethodChange(long school, long actor) {
        enabled();
        lock(school);
        requireAuthority(school, actor);
        withdrawChange(school, actor, "WITHDRAWN");
    }

    private void withdrawChange(long school, Long actor, String outcome) {
        if (sql.sql("""
                UPDATE subscription_runtime.method_change SET cancel_requested_at=clock_timestamp(),reconcile_at=clock_timestamp(),
                    outcome=:outcome
                WHERE institution_id=:school AND closed_at IS NULL AND cancel_requested_at IS NULL
                """).param("school", school).param("outcome", outcome).update() != 0) {
            audit(school, actor, null, "METHOD_CHANGE_" + outcome, null);
        }
    }

    @Transactional
    boolean claimChange(Contract change) {
        lock(change.institutionId());
        if (authority(change.institutionId(), change.actorId()) == null) return false;
        return sql.sql("""
                UPDATE subscription_runtime.method_change SET sent_at=clock_timestamp(),reconcile_at=clock_timestamp()+interval '30 seconds'
                WHERE ref=:ref AND sent_at IS NULL AND cancel_requested_at IS NULL AND closed_at IS NULL
                """).param("ref", change.ref()).update() == 1;
    }

    /** Vence un cambio pendiente si el próximo cobro se acerca o si el pagador no lo completó en 2 días. */
    @Transactional
    void expireChange(Contract change) {
        lock(change.institutionId());
        sql.sql("""
                UPDATE subscription_runtime.method_change SET cancel_requested_at=clock_timestamp(),reconcile_at=clock_timestamp(),
                    outcome='EXPIRED'
                WHERE ref=:ref AND closed_at IS NULL AND cancel_requested_at IS NULL AND provider_status='pending'
                  AND (created_at<clock_timestamp()-interval '2 days'
                    OR first_charge_at<clock_timestamp()+make_interval(hours=>:margin))
                """).param("ref", change.ref()).param("margin", (int) CHANGE_ACTIVATION_MARGIN.toHours()).update();
    }

    @Transactional
    void closeUnsentChange(Contract change) {
        lock(change.institutionId());
        sql.sql("""
                UPDATE subscription_runtime.method_change SET closed_at=clock_timestamp()
                WHERE ref=:ref AND sent_at IS NULL AND closed_at IS NULL AND cancel_requested_at IS NOT NULL
                """).param("ref", change.ref()).update();
    }

    /**
     * Observa la autorización nueva. Cuando queda autorizada y respeta la fecha, en una sola transacción: el contrato
     * anterior pasa a cancelación (la reconciliación la confirma en Mercado Pago) y la autorización nueva se convierte
     * en el contrato abierto. Si el contrato anterior ya no está autorizado, cambió su próximo cobro o queda poco margen,
     * la autorización nueva se cancela: nunca hay dos cobros para el mismo ciclo ni un ciclo sin cobertura.
     */
    @Transactional
    String observeChange(Contract change, String id, String status, OffsetDateTime version, String checkout,
                         OffsetDateTime next, Long payer, boolean respected) {
        lock(change.institutionId());
        int updated = sql.sql("""
                UPDATE subscription_runtime.method_change SET provider_id=:id,provider_status=:status,provider_modified=:version,
                    provider_payer=coalesce(provider_payer,CAST(:payer AS bigint)),checkout_url=:checkout,next_charge=:next,
                    closed_at=CASE WHEN :status='cancelled' THEN coalesce(closed_at,clock_timestamp()) ELSE closed_at END,
                    outcome=CASE WHEN :status='cancelled' THEN coalesce(outcome,'WITHDRAWN') ELSE outcome END
                WHERE ref=:ref AND closed_at IS NULL AND (provider_id IS NULL OR provider_id=:id)
                  AND (provider_modified IS NULL OR provider_modified<:version OR
                      (provider_modified=:version AND :status='cancelled' AND provider_status<>'cancelled'))
                """).param("ref", change.ref()).param("id", id).param("status", status).param("version", version)
                .param("payer", payer, java.sql.Types.BIGINT).param("checkout", checkout)
                .param("next", next, java.sql.Types.TIMESTAMP_WITH_TIMEZONE).update();
        var current = change(change.ref());
        if (updated == 0 || current.closedAt() != null || current.cancelAt() != null || !"authorized".equals(status)) {
            if (updated != 0 && !respected) withdrawChange(change.institutionId(), null, "REJECTED");
            return status;
        }
        if (!respected) {
            withdrawChange(change.institutionId(), null, "REJECTED");
            return status;
        }
        boolean replaceable = sql.sql("""
                SELECT EXISTS (SELECT 1 FROM subscription_runtime.contract c WHERE c.ref=:old AND c.closed_at IS NULL
                    AND c.cancel_requested_at IS NULL AND c.provider_status='authorized' AND c.next_charge=:first
                    AND c.next_charge>clock_timestamp()+make_interval(hours=>:margin))
                """).param("old", change.replaces()).param("first", change.firstChargeAt())
                .param("margin", (int) CHANGE_ACTIVATION_MARGIN.toHours()).query(Boolean.class).single();
        if (!replaceable) {
            withdrawChange(change.institutionId(), null, "SUPERSEDED");
            return status;
        }
        sql.sql("""
                UPDATE subscription_runtime.contract SET cancel_requested_at=clock_timestamp(),closed_at=clock_timestamp(),
                    reconcile_at=clock_timestamp()
                WHERE ref=:old
                """).param("old", change.replaces()).update();
        sql.sql("""
                UPDATE subscription_runtime.method_change SET closed_at=clock_timestamp(),outcome='ACTIVATED' WHERE ref=:ref
                """).param("ref", change.ref()).update();
        sql.sql("""
                INSERT INTO subscription_runtime.contract(ref,institution_id,plan_version,actor_id,authority_id,provider_mode,
                    provider_id,provider_status,provider_modified,provider_payer,next_charge,sent_at,first_charge_at,replaces,
                    reconcile_at)
                SELECT ref,institution_id,plan_version,actor_id,authority_id,provider_mode,provider_id,provider_status,
                    provider_modified,provider_payer,next_charge,sent_at,first_charge_at,contract_ref,clock_timestamp()+interval '1 day'
                FROM subscription_runtime.method_change WHERE ref=:ref
                """).param("ref", change.ref()).update();
        audit(change.institutionId(), null, change.replaces(), "RENEWAL_REPLACED", null);
        audit(change.institutionId(), null, change.ref(), "METHOD_CHANGED", null);
        return status;
    }

    List<Contract> dueChanges() {
        return sql.sql("""
                WITH due AS (SELECT ref FROM subscription_runtime.method_change
                    WHERE closed_at IS NULL AND provider_mode=:mode AND reconcile_at<=clock_timestamp()
                      AND (sent_at IS NOT NULL OR cancel_requested_at IS NOT NULL)
                    ORDER BY reconcile_at LIMIT 1 FOR UPDATE SKIP LOCKED),
                claimed AS (UPDATE subscription_runtime.method_change m SET attempts=m.attempts+1,
                    reconcile_at=clock_timestamp()+interval '8 minutes' FROM due WHERE m.ref=due.ref RETURNING m.*)
                """ + CHANGE.replace("subscription_runtime.method_change m", "claimed m"))
                .param("mode", settings.mode().name()).query(SubscriptionLedger::change).list();
    }

    void changeResult(Contract change, boolean done) {
        sql.sql("""
                UPDATE subscription_runtime.method_change SET attempts=CASE WHEN :done THEN 0 ELSE attempts END,
                    reconcile_at=clock_timestamp()+make_interval(mins=>CASE WHEN :done THEN 30 ELSE
                        least(720,1<<least(attempts,10)) END)
                WHERE ref=:ref AND attempts=:attempts
                  AND cancel_requested_at IS NOT DISTINCT FROM CAST(:claimedCancellation AS timestamptz)
                """).param("ref", change.ref()).param("done", done).param("attempts", change.attempts())
                .param("claimedCancellation", change.cancelAt(), java.sql.Types.TIMESTAMP_WITH_TIMEZONE).update();
    }
}
