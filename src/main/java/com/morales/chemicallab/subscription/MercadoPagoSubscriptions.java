package com.morales.chemicallab.subscription;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

@Component
class MercadoPagoSubscriptions {
    private static final Logger LOG = LoggerFactory.getLogger(MercadoPagoSubscriptions.class);
    private static final Set<String> KNOWN_SEGMENTS = Set.of("users", "me", "preapproval", "search", "authorized_payments", "v1", "payments");
    private static final Pattern EMAIL = Pattern.compile("[^\\s@<>\"']+@[^\\s@<>\"']+");

    /** La respuesta no pudo verificarse; {@code reason} nombra la condición (nunca valores) para el diagnóstico. */
    static final class Unverified extends RuntimeException {
        private final String reason;
        Unverified() { this("unspecified"); }
        Unverified(String reason) {
            super("Mercado Pago response could not be verified: " + reason);
            this.reason = reason;
        }
        String reason() { return reason; }
    }

    private final SubscriptionSettings settings;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    MercadoPagoSubscriptions(SubscriptionSettings settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
    }

    /** Antes de crear o cancelar: la cuenta vendedora es la configurada, de Perú y del entorno correcto. */
    void verifySeller() {
        if (settings.mode() == SubscriptionSettings.Mode.LOCAL_TEST) return;
        String mismatch = sellerMismatch(get("/users/me"));
        if (mismatch != null) throw new Unverified(mismatch);
    }

    /** En pruebas, el vendedor debe ser una cuenta de prueba (tag test_user); en LIVE, nunca. */
    boolean sellerMatches(JsonNode user) { return sellerMismatch(user) == null; }

    /** Nombre de la primera condición del vendedor que no se cumple, o null si todas se cumplen. */
    private String sellerMismatch(JsonNode user) {
        boolean testUser = StreamSupport.stream(user.path("tags").spliterator(), false)
                .anyMatch(tag -> "test_user".equals(tag.asText()));
        if (user.path("id").asLong() != settings.sellerId()) return "seller_id";
        if (!"MPE".equals(user.path("site_id").asText())) return "seller_site";
        if (testUser == settings.live()) return "seller_test_user_tag";
        return null;
    }

    JsonNode me() { return get("/users/me"); }

    JsonNode create(UUID reference, long institutionId, BigDecimal amount, String currency,
                    OffsetDateTime firstCharge, String payerEmail) {
        var recurring = new java.util.LinkedHashMap<String, Object>(Map.of(
                "frequency", 1, "frequency_type", "months", "transaction_amount", amount, "currency_id", currency));
        // Pago preparado en la prueba: el primer cobro se solicita para el fin de la prueba, nunca antes.
        if (firstCharge != null) recurring.put("start_date", startDate(firstCharge));
        return send("POST", "/preapproval", Map.of("status", "pending", "reason", reason(reference),
                "external_reference", reference.toString(), "payer_email", payerEmail,
                "back_url", settings.returnUrl(institutionId), "auto_recurring", recurring));
    }

    static String startDate(OffsetDateTime value) {
        return value.withOffsetSameInstant(java.time.ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX"));
    }

    List<String> find(UUID reference) {
        var query = "/preapproval/search?limit=20&q=" + URLEncoder.encode(reason(reference), StandardCharsets.UTF_8);
        return results(query).stream().filter(row -> reference.toString().equals(row.path("external_reference").asText()))
                .map(row -> checkedId(row.path("id").asText())).distinct().toList();
    }

    JsonNode subscription(String id) { return get("/preapproval/" + checkedId(id)); }
    JsonNode invoice(String id) { return get("/authorized_payments/" + checkedId(id)); }
    JsonNode payment(String id) { return get("/v1/payments/" + checkedId(id)); }

    List<String> invoices(String parameter, String id, int offset) {
        return results("/authorized_payments/search?limit=20&offset=" + offset + "&" + parameter + "=" + checkedId(id))
                .stream().map(row -> checkedId(row.path("id").asText())).distinct().toList();
    }

    void cancel(String id) {
        verifySeller();
        send("PUT", "/preapproval/" + checkedId(id), Map.of("status", "canceled"));
    }

    private List<JsonNode> results(String path) {
        JsonNode results = get(path).path("results");
        require(results.isArray(), "results_array");
        return StreamSupport.stream(results.spliterator(), false).toList();
    }

    private JsonNode get(String path) { return send("GET", path, null); }

    private JsonNode send(String method, String path, Object body) {
        int status = 0;
        try {
            var request = HttpRequest.newBuilder(settings.api().resolve(path)).timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/json");
            if (settings.mode() != SubscriptionSettings.Mode.LOCAL_TEST) {
                request.header("Authorization", "Bearer " + settings.token());
            }
            if (body == null) request.GET();
            else request.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            status = response.statusCode();
            if (status < 200 || status >= 300) {
                logFailure(method, path, status, null, errorDetail(response.body()));
                throw new Unverified("http_status");
            }
            JsonNode result = json.readTree(response.body());
            if (result == null || !result.isObject()) {
                logFailure(method, path, status, null, "response_not_json_object");
                throw new Unverified("response_not_json_object");
            }
            return result;
        } catch (IOException ex) {
            logFailure(method, path, status, ex, null);
            throw new Unverified("io_error");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            logFailure(method, path, status, ex, null);
            throw new Unverified("interrupted");
        }
    }

    /** WARN sin token, correo, cuerpos ni clave de webhook: método, ruta sin identificadores, HTTP, excepción y campos acotados. */
    private void logFailure(String method, String path, int status, Exception ex, String detail) {
        LOG.warn("Mercado Pago request failed: method={} path={} http={} exception={} detail={}", method, safePath(path),
                status > 0 ? status : "-", ex != null ? ex.getClass().getSimpleName() : "-", detail != null ? detail : "-");
    }

    /** Ruta sin identificadores ni query: los segmentos desconocidos pasan a {id}. */
    static String safePath(String path) {
        String clean = path.split("\\?", 2)[0];
        var out = new StringBuilder();
        for (String segment : clean.split("/")) {
            if (segment.isEmpty()) continue;
            out.append('/').append(KNOWN_SEGMENTS.contains(segment) ? segment : "{id}");
        }
        return out.length() == 0 ? "/" : out.toString();
    }

    /** Solo error, message y cause[].code de la respuesta de error, acotados y sanitizados. */
    String errorDetail(String body) {
        try {
            JsonNode node = json.readTree(body);
            if (node == null || !node.isObject()) return "body_not_json_object";
            var codes = new java.util.ArrayList<String>();
            for (JsonNode cause : node.path("cause")) {
                if (codes.size() >= 5) break;
                String code = sanitize(cause.path("code").asText(""), 40);
                if (!code.isEmpty()) codes.add(code);
            }
            return "error=" + sanitize(node.path("error").asText(""), 60)
                    + " message=" + sanitize(node.path("message").asText(""), 160) + " cause=" + codes;
        } catch (IOException ex) {
            return "body_not_json";
        }
    }

    private String sanitize(String value, int max) {
        String clean = EMAIL.matcher(value).replaceAll("[email]");
        String token = settings.token();
        if (token != null && token.length() >= 8) clean = clean.replace(token, "[token]");
        String secret = settings.webhookSecret();
        if (secret != null && secret.length() >= 8) clean = clean.replace(secret, "[secret]");
        clean = clean.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        return clean.length() > max ? clean.substring(0, max) + "..." : clean;
    }

    /** Mercado Pago rechaza un reason de más de 60 caracteres (HTTP 400). */
    static final int REASON_MAX = 60;
    private static final String REASON_BRAND = "ChemicalLab";

    /**
     * Única fuente del texto de la suscripción, usada al crear y al buscar con q. Es una marca fija legible para el comprador
     * más el UUID completo, que acota la búsqueda; el nombre del plan no entra, así que renombrar el plan no puede
     * superar el límite. La marca se recorta si hiciera falta para que el resultado nunca pase de 60 caracteres.
     */
    static String reason(UUID ref) {
        String id = ref.toString();
        int room = REASON_MAX - id.length() - 1;
        String brand = REASON_BRAND.length() > room ? REASON_BRAND.substring(0, room) : REASON_BRAND;
        return brand + " " + id;
    }

    static String checkedId(String id) {
        require(id != null && id.matches("[A-Za-z0-9_-]{1,80}"), "provider_id_format");
        return id;
    }

    static OffsetDateTime time(JsonNode node, String field) {
        if (!node.hasNonNull(field)) return null;
        try { return OffsetDateTime.parse(node.path(field).asText()); }
        catch (java.time.format.DateTimeParseException ex) { throw new Unverified("date_format_" + field); }
    }

    static boolean amount(JsonNode node, String field, BigDecimal expected) {
        try { return new BigDecimal(node.path(field).asText()).compareTo(expected) == 0; }
        catch (NumberFormatException ex) { return false; }
    }

    static void require(boolean condition) {
        if (!condition) throw new Unverified();
    }

    /** Igual que {@link #require(boolean)}, pero deja el nombre de la condición en el motivo del fallo. */
    static void require(boolean condition, String name) {
        if (!condition) throw new Unverified(name);
    }
}
