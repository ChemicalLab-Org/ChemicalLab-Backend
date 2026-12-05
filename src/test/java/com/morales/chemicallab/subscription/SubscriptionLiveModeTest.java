package com.morales.chemicallab.subscription;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.net.URI;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Modo LIVE apagado por defecto: doble interruptor, configuración estricta y entornos que nunca se mezclan. */
class SubscriptionLiveModeTest {
    private static final String SECRET = "x".repeat(16);

    private static SubscriptionSettings live(Consumer<SubscriptionSettings> change) {
        var settings = new SubscriptionSettings();
        settings.setMode(SubscriptionSettings.Mode.MERCADO_PAGO_LIVE);
        settings.setLiveConfirmed(true);
        settings.setToken("APP_USR-fictitious");
        settings.setWebhookSecret(SECRET);
        settings.setSellerId(11);
        settings.setApplicationId(12);
        settings.setReturnUrl(URI.create("https://chemicallab.example/suscripcion-institucional"));
        change.accept(settings);
        return settings;
    }

    private static MockEnvironment prod() { return new MockEnvironment().withProperty("x", "y"); }

    @Test
    void liveRequiresBothSwitchesAndNeverDefaults() {
        assertThat(new SubscriptionSettings().paymentsEnabled()).isFalse();
        assertThatCode(() -> live(s -> {}).validate(prod())).doesNotThrowAnyException();
        assertThatThrownBy(() -> live(s -> s.setLiveConfirmed(false)).validate(prod())).isInstanceOf(IllegalStateException.class);
        var confirmedOnly = new SubscriptionSettings();
        confirmedOnly.setLiveConfirmed(true);
        assertThatThrownBy(() -> confirmedOnly.validate(prod())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void liveConfigurationIsStrict() {
        assertThatThrownBy(() -> live(s -> s.setToken("")).validate(prod())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> live(s -> s.setToken("TEST-123")).validate(prod())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> live(s -> s.setWebhookSecret("short")).validate(prod())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> live(s -> s.setSellerId(0)).validate(prod())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> live(s -> s.setApplicationId(0)).validate(prod())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> live(s -> s.setReturnUrl(URI.create("http://127.0.0.1:4250/x"))).validate(prod()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> live(s -> s.setReturnUrl(null)).validate(prod())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void localProviderIsRefusedWithTheProdProfile() {
        var local = new SubscriptionSettings();
        local.setMode(SubscriptionSettings.Mode.LOCAL_TEST);
        var env = new MockEnvironment();
        env.setActiveProfiles("prod");
        assertThatThrownBy(() -> local.validate(env)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void webhookLiveModeIsNeverMixed() {
        assertThat(SubscriptionController.liveModeMatches(true, true)).isTrue();
        assertThat(SubscriptionController.liveModeMatches(false, false)).isTrue();
        assertThat(SubscriptionController.liveModeMatches(false, true)).isFalse();
        assertThat(SubscriptionController.liveModeMatches(true, false)).isFalse();
        assertThat(SubscriptionController.liveModeMatches("true", true)).isFalse();
        assertThat(SubscriptionController.liveModeMatches(null, false)).isFalse();
    }

    @Test
    void sellerMustBeATestAccountOnlyInTestMode() throws Exception {
        var json = new ObjectMapper();
        var testSeller = json.readTree("{\"id\":11,\"site_id\":\"MPE\",\"tags\":[\"normal\",\"test_user\"]}");
        var realSeller = json.readTree("{\"id\":11,\"site_id\":\"MPE\",\"tags\":[\"normal\"]}");
        var otherSite = json.readTree("{\"id\":11,\"site_id\":\"MLA\",\"tags\":[\"normal\"]}");
        var liveProvider = new MercadoPagoSubscriptions(live(s -> {}), json);
        assertThat(liveProvider.sellerMatches(realSeller)).isTrue();
        assertThat(liveProvider.sellerMatches(testSeller)).isFalse();
        assertThat(liveProvider.sellerMatches(otherSite)).isFalse();
        var test = new SubscriptionSettings();
        test.setMode(SubscriptionSettings.Mode.MERCADO_PAGO_TEST);
        test.setSellerId(11);
        var testProvider = new MercadoPagoSubscriptions(test, json);
        assertThat(testProvider.sellerMatches(testSeller)).isTrue();
        assertThat(testProvider.sellerMatches(realSeller)).isFalse();
    }
}
