package gr.uoa.di.madgik.StatisticChartGenerator_App;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AllowedClientsValidatorTest {

    private final AllowedClientsValidator validator = new AllowedClientsValidator(Set.of("stats-tool-beta"));

    private static Jwt jwt(String azp, List<String> aud) {
        Jwt.Builder b = Jwt.withTokenValue("t").header("alg", "RS256").subject("s")
            .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60));
        if (azp != null) b.claim("azp", azp);
        if (aud != null) b.audience(aud);
        return b.build();
    }

    @Test
    void acceptsAllowedAzp() {
        assertFalse(validator.validate(jwt("stats-tool-beta", null)).hasErrors());
    }

    @Test
    void acceptsAllowedAudience() {
        assertFalse(validator.validate(jwt("other", List.of("account", "stats-tool-beta"))).hasErrors());
    }

    @Test
    void rejectsOtherClient() {
        assertTrue(validator.validate(jwt("some-other-client", List.of("account"))).hasErrors());
    }

    @Test
    void rejectsTokenWithoutAzpOrAud() {
        assertTrue(validator.validate(jwt(null, null)).hasErrors());
    }

    @Test
    void requiresAtLeastOneClient() {
        assertThrows(IllegalArgumentException.class, () -> new AllowedClientsValidator(Set.of()));
    }
}
