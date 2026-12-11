package io.schnappy.chat.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The decoder Boot builds takes its keys from the refreshing source - one fetch shared with the warm-up - and that
 * source refreshes the set in the background before it expires, keeps doing so after a failed refresh, and serves the
 * last keys while Keycloak does not answer. A stub JWK endpoint serves one RSA key (or 503 while "down") and counts its
 * fetches.
 */
class KeycloakKeysConfigTest {

    private static final String ISSUER = "https://auth.example.test/realms/schnappy";

    private RSAKey key;
    private HttpServer server;
    private final AtomicInteger fetches = new AtomicInteger();
    private final AtomicBoolean down = new AtomicBoolean();
    private final BlockingQueue<Boolean> served = new LinkedBlockingQueue<>();

    /**
     * What the key source logged, read from its logger: the console shows nothing once a test with the "test" profile has
     * set Logback up in this JVM (logback-spring.xml has appenders for other profiles alone).
     */
    private final List<String> logged = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> listener = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            logged.add(event.getFormattedMessage());
        }
    };

    @BeforeEach
    void listenAndServeKeys() throws JOSEException, IOException {
        listener.start();
        ((Logger) LoggerFactory.getLogger(KeycloakKeysConfig.class)).addAppender(listener);
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
        byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/certs", exchange -> {
            fetches.incrementAndGet();
            if (down.get()) {
                exchange.sendResponseHeaders(503, -1);
                served.add(false);
            } else {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                served.add(true);
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        ((Logger) LoggerFactory.getLogger(KeycloakKeysConfig.class)).detachAppender(listener);
    }

    @Test
    void bootsDecoderUsesTheRefreshingSourceItsKeysAreFetchedOnceForBoth() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OAuth2ResourceServerAutoConfiguration.class))
                .withUserConfiguration(KeycloakKeysConfig.class)
                .withPropertyValues(
                        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=" + certsUrl(),
                        "spring.security.oauth2.resourceserver.jwt.issuer-uri=" + ISSUER)
                .run(context -> {
                    JwtDecoder decoder = context.getBean(JwtDecoder.class);
                    @SuppressWarnings("unchecked")
                    JWKSource<SecurityContext> source = context.getBean("keycloakJwkSource", JWKSource.class);

                    assertThat(decoder.decode(token(ISSUER)).getSubject()).isEqualTo("someone");
                    assertThat(decoder.decode(token(ISSUER)).getSubject()).isEqualTo("someone");
                    // the warm-up's call: served from the cache the decoder filled - Spring's own source has its own
                    assertThat(source.get(allKeys(), null)).hasSize(1);
                    assertThat(fetches).hasValue(1);
                });
    }

    @Test
    void bootsIssuerValidationStays() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OAuth2ResourceServerAutoConfiguration.class))
                .withUserConfiguration(KeycloakKeysConfig.class)
                .withPropertyValues(
                        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=" + certsUrl(),
                        "spring.security.oauth2.resourceserver.jwt.issuer-uri=" + ISSUER)
                .run(context -> {
                    JwtDecoder decoder = context.getBean(JwtDecoder.class);
                    String foreign = token("https://elsewhere.test/realms/schnappy");

                    assertThatThrownBy(() -> decoder.decode(foreign))
                            .hasMessageContaining("iss");
                });
    }

    @Test
    void withoutAJwkSetUriThereIsNoKeySourceAsBootBuildsNoDecoder() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OAuth2ResourceServerAutoConfiguration.class))
                .withUserConfiguration(KeycloakKeysConfig.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean("keycloakJwkSource");
                    assertThat(context).doesNotHaveBean(JwtDecoder.class);
                });
    }

    @Test
    void theSetIsRefreshedInTheBackgroundBeforeItExpires() throws Exception {
        try (var source = shortLivedSource()) {
            assertThat(source.get(allKeys(), null)).hasSize(1);
            assertThat(served.take()).isTrue();

            // no further get: only the scheduled refresh can make the second fetch, before the 3 s run out
            assertThat(served.poll(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aFailedScheduledRefreshDoesNotEndTheSchedule() throws Exception {
        try (var source = shortLivedSource()) {
            assertThat(source.get(allKeys(), null)).hasSize(1);
            assertThat(served.take()).isTrue();

            // Keycloak down for the next scheduled refresh: it fails ...
            down.set(true);
            assertThat(served.poll(5, TimeUnit.SECONDS)).isFalse();
            down.set(false);
            // ... and a later one still comes, with no request in between (a second may have failed before the stub was
            // up again)
            Boolean next = served.poll(10, TimeUnit.SECONDS);
            while (Boolean.FALSE.equals(next)) {
                next = served.poll(10, TimeUnit.SECONDS);
            }
            assertThat(next).isTrue();
        }
    }

    @Test
    void whileKeycloakIsDownTheLastKeysAreServedPastTheirExpiry() throws Exception {
        try (var source = shortLivedSource()) {
            assertThat(source.get(allKeys(), null)).hasSize(1);
            assertThat(served.take()).isTrue();
            long fetched = System.nanoTime();
            down.set(true);
            // past the 3 s the fetched set lives, refresh after refresh fails (each asks twice) and the keys are served
            // all the same; without outage tolerance the first failure ends the schedule (no further request comes) and
            // the keys with it
            while (Duration.ofNanos(System.nanoTime() - fetched).compareTo(Duration.ofSeconds(3)) <= 0) {
                assertThat(served.poll(10, TimeUnit.SECONDS)).isFalse();
                assertThat(source.get(allKeys(), null)).hasSize(1);
            }
            assertThat(logged).anyMatch(m -> m.contains("the last keys are served"))
                    .noneMatch(m -> m.contains("no last keys are left"));
        }
    }

    @Test
    void withNoLastKeysAFailedFetchSaysThatRequestsAreRefused() throws Exception {
        down.set(true);
        try (var source = shortLivedSource()) {
            JWKSelector all = allKeys();
            assertThatThrownBy(() -> source.get(all, null)).isInstanceOf(KeySourceException.class);
            assertThat(logged).anyMatch(m -> m.contains("no last keys are left"));
        }
    }

    @Test
    void theAppsOwnDecoderKeepsTheLastKeysForFiftyMinutes() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OAuth2ResourceServerAutoConfiguration.class))
                .withUserConfiguration(KeycloakKeysConfig.class)
                .withPropertyValues(
                        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=" + certsUrl(),
                        "spring.security.oauth2.resourceserver.jwt.issuer-uri=" + ISSUER)
                .run(context -> {
                    JwtDecoder decoder = context.getBean(JwtDecoder.class);
                    assertThat(decoder.decode(token(ISSUER)).getSubject()).isEqualTo("someone");
                    down.set(true);
                    // a key the set does not hold makes a fetch at once: it fails, and the log says how long the last
                    // keys serve - the bean's own window (3000 s, less the seconds this test took)
                    String forged = strangersToken();
                    assertThatThrownBy(() -> decoder.decode(forged)).isInstanceOf(JwtException.class);

                    assertThat(logged).anyMatch(m -> m.matches(".*the last keys are served, for at least (29\\d\\d|3000) s more"));
                    assertThat(decoder.decode(token(ISSUER)).getSubject()).isEqualTo("someone");
                });
    }

    @Test
    void tokensWithMadeUpKeyIdsDoNotEachMakeAFetch() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OAuth2ResourceServerAutoConfiguration.class))
                .withUserConfiguration(KeycloakKeysConfig.class)
                .withPropertyValues(
                        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=" + certsUrl(),
                        "spring.security.oauth2.resourceserver.jwt.issuer-uri=" + ISSUER)
                .run(context -> {
                    JwtDecoder decoder = context.getBean(JwtDecoder.class);
                    String forged = strangersToken();

                    for (int i = 0; i < 100; i++) {
                        assertThatThrownBy(() -> decoder.decode(forged)).isInstanceOf(JwtException.class);
                    }
                    // two a 5 s interval, the first included: 10 leaves a slow machine 25 s for the loop
                    assertThat(fetches.get()).isLessThanOrEqualTo(10);
                    assertThat(decoder.decode(token(ISSUER)).getSubject()).isEqualTo("someone");
                });
    }

    /**
     * 3 s to live, refreshed 1 s ahead (Nimbus wants ahead + refresh timeout below it), 60 s of outage tolerance, two
     * fetches at most a 100 ms.
     */
    private JWKSetBasedJWKSource<SecurityContext> shortLivedSource() {
        return (JWKSetBasedJWKSource<SecurityContext>) KeycloakKeysConfig.refreshingKeySource(certsUrl(),
                Duration.ofSeconds(3), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(60),
                Duration.ofMillis(100));
    }

    private URL certsUrl() {
        try {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/certs").toURL();
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JWKSelector allKeys() {
        return new JWKSelector(new JWKMatcher.Builder().build());
    }

    private String token(String issuer) throws JOSEException {
        return token(issuer, key);
    }

    /** A token of this issuer signed with a key Keycloak never served. */
    private static String strangersToken() throws JOSEException {
        return token(ISSUER, new RSAKeyGenerator(2048).keyID("made-up").generate());
    }

    private static String token(String issuer, RSAKey signer) throws JOSEException {
        var claims = new JWTClaimsSet.Builder()
                .subject("someone")
                .issuer(issuer)
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(signer));
        return jwt.serialize();
    }
}
