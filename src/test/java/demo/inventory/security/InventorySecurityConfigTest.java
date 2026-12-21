package demo.inventory.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

import javax.crypto.spec.SecretKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class InventorySecurityConfigTest {
    private final byte[] secret = new byte[32];
    private final InventorySecurityConfig config = new InventorySecurityConfig();

    @Test
    void acceptsOnlyIndependentIssuerAndAudience() {
        var decoder = config.jwtDecoder(Base64.getEncoder().encodeToString(secret),
                "inventory-demo-auth", "inventory-demo");
        assertEquals("42", decoder.decode(token("inventory-demo-auth", "inventory-demo")).getSubject());
        assertThrows(JwtException.class, () -> decoder.decode(token("mango-auth", "inventory-demo")));
        assertThrows(JwtException.class, () -> decoder.decode(token("inventory-demo-auth", "mango")));
        assertThrows(IllegalStateException.class, () -> config.jwtDecoder("", "inventory-demo-auth", "inventory-demo"));
    }

    private String token(String issuer, String audience) {
        var encoder = new NimbusJwtEncoder(new com.nimbusds.jose.jwk.source.ImmutableSecret<>(
                new SecretKeySpec(secret, "HmacSHA256")));
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(issuer).audience(List.of(audience)).subject("42")
                .issuedAt(now).expiresAt(now.plusSeconds(120)).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
}
