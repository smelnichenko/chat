package io.schnappy.chat.config;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSetSourceWithHealthStatusReporting;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.OutageTolerantJWKSetSource;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jose.util.events.Event;
import com.nimbusds.jose.util.health.HealthReport;
import com.nimbusds.jose.util.health.HealthStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.JwkSetUriJwtDecoderBuilderCustomizer;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Keycloak's signing keys, fetched once before the app takes traffic and then refreshed in the background ahead of
 * their expiry.
 *
 * <p>Spring Security's own JWK source caches the key set for five minutes with refresh-ahead off: the first request
 * after a start fetched it from Keycloak (on the Pis, over TLS), and so did the first request after every expiry - one
 * request per pod every five minutes waited on Keycloak. This source refreshes the set on a schedule before it expires,
 * and {@link StartupWarmUp} fetches it before the app reports ready. Boot's decoder stays as configured (its
 * algorithms, issuer validation and type check): only its key selector is replaced, with the same algorithms. Present
 * where Boot builds that decoder - a JWK set URI is configured.
 *
 * <p>When Keycloak does not answer, the last keys fetched are served for about {@link #OUTAGE_TTL} (up to one
 * {@link #CACHE_TTL} more: the last renewal lives a whole one) instead of failing every request once the cache expires;
 * a failed fetch so also keeps the scheduled refresh going (Nimbus re-arms it only after a load that returned keys). The
 * cost: a key Keycloak rotated in, or revoked, during the outage is not seen until it answers again. A pod started
 * during an outage has no last keys: its signed-in requests get 401 until Keycloak answers. Both are logged at WARN -
 * each fetch that fell back on the last keys, and each that had none.
 *
 * <p>A token naming a key the set does not hold makes a fetch at once - how a rotated key is found. Those fetches are
 * limited to two per {@link #FETCH_INTERVAL}, so tokens with made-up key ids flood neither Keycloak nor the log.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "spring.security.oauth2.resourceserver.jwt", name = "jwk-set-uri")
public class KeycloakKeysConfig {

    /** Nimbus's defaults, as Spring Security's source had them: five minutes, at most 15 s for one refresh. */
    static final Duration CACHE_TTL = Duration.ofMillis(JWKSourceBuilder.DEFAULT_CACHE_TIME_TO_LIVE);
    static final Duration REFRESH_TIMEOUT = Duration.ofMillis(JWKSourceBuilder.DEFAULT_CACHE_REFRESH_TIMEOUT);
    /** The background refresh starts this long before the cached set expires. */
    static final Duration REFRESH_AHEAD = Duration.ofMillis(JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME);
    /** How long the last keys are served while Keycloak does not answer: Nimbus's default, ten cache lifetimes. */
    static final Duration OUTAGE_TTL = CACHE_TTL.multipliedBy(10);
    /** Two fetches at most in this time, whoever asks: a key rotated in right after two is found this much later. */
    static final Duration FETCH_INTERVAL = Duration.ofSeconds(5);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(2);
    private static final int SIZE_LIMIT_BYTES = 50 * 1024;

    @Bean
    JWKSource<SecurityContext> keycloakJwkSource(OAuth2ResourceServerProperties properties)
            throws MalformedURLException {
        String jwkSetUri = properties.getJwt().getJwkSetUri();
        Assert.hasText(jwkSetUri, "spring.security.oauth2.resourceserver.jwt.jwk-set-uri is empty");
        return refreshingKeySource(URI.create(jwkSetUri).toURL(), CACHE_TTL, REFRESH_TIMEOUT, REFRESH_AHEAD, OUTAGE_TTL,
                FETCH_INTERVAL);
    }

    @Bean
    JwkSetUriJwtDecoderBuilderCustomizer keycloakKeySelector(JWKSource<SecurityContext> keycloakJwkSource,
                                                             OAuth2ResourceServerProperties properties) {
        Set<JWSAlgorithm> algorithms = properties.getJwt().getJwsAlgorithms().stream()
                .map(JWSAlgorithm::parse)
                .collect(Collectors.toUnmodifiableSet());
        return builder -> builder.jwtProcessorCustomizer(processor ->
                processor.setJWSKeySelector(new JWSVerificationKeySelector<>(algorithms, keycloakJwkSource)));
    }

    /**
     * A cached JWK source whose set is refreshed on a schedule {@code refreshAhead} before it expires, so no request
     * waits for a refresh while Keycloak answers, and served from the last fetch for {@code outageTtl} while it does
     * not.
     */
    static JWKSource<SecurityContext> refreshingKeySource(URL jwkSetUrl, Duration cacheTtl, Duration refreshTimeout,
                                                          Duration refreshAhead, Duration outageTtl,
                                                          Duration fetchInterval) {
        var retriever = new DefaultResourceRetriever(
                (int) HTTP_TIMEOUT.toMillis(), (int) HTTP_TIMEOUT.toMillis(), SIZE_LIMIT_BYTES);
        return JWKSourceBuilder.<SecurityContext>create(jwkSetUrl, retriever)
                .cache(cacheTtl.toMillis(), refreshTimeout.toMillis())
                .refreshAheadCache(refreshAhead.toMillis(), true)
                .outageTolerant(outageTtl.toMillis(), KeycloakKeysConfig::lastKeysServed)
                .healthReporting(KeycloakKeysConfig::noKeys)
                .rateLimited(fetchInterval.toMillis())
                .build();
    }

    private static void lastKeysServed(
            Event<OutageTolerantJWKSetSource<SecurityContext>, SecurityContext> event) {
        if (event instanceof OutageTolerantJWKSetSource.OutageEvent<SecurityContext> outage) {
            log.warn("Keycloak signing keys: Keycloak does not answer ({}) - the last keys are served, for at least {} s more",
                    outage.getException().getMessage(), outage.getRemainingTime() / 1000);
        }
    }

    /** Above the outage tolerance in Nimbus's stack: not healthy only when a fetch failed and no last keys stood in. */
    private static void noKeys(
            HealthReport<JWKSetSourceWithHealthStatusReporting<SecurityContext>, SecurityContext> report) {
        if (report.getHealthStatus() == HealthStatus.NOT_HEALTHY) {
            log.warn("Keycloak signing keys: Keycloak does not answer ({}) and no last keys are left - signed-in requests get 401",
                    report.getException().getMessage());
        }
    }
}
