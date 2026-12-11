package gr.uoa.di.madgik.StatisticChartGenerator_App;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;
import java.util.Set;

/**
 * Accepts a JWT only when it was issued to one of the allowed clients: its {@code azp} (authorized party)
 * is in the set, or its {@code aud} contains one of them. Without this, any token from the issuer's realm
 * would be accepted, whichever client it was issued for.
 */
public class AllowedClientsValidator implements OAuth2TokenValidator<Jwt> {

    private final Set<String> allowed;

    public AllowedClientsValidator(Set<String> allowed) {
        if (allowed == null || allowed.isEmpty()) throw new IllegalArgumentException("no allowed clients");
        this.allowed = Set.copyOf(allowed);
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        String azp = jwt.getClaimAsString("azp");
        if (azp != null && allowed.contains(azp)) return OAuth2TokenValidatorResult.success();
        List<String> aud = jwt.getAudience();
        if (aud != null && aud.stream().anyMatch(allowed::contains)) return OAuth2TokenValidatorResult.success();
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token",
            "token was not issued to an allowed client (azp=" + azp + ", aud=" + aud + ")", null));
    }
}
