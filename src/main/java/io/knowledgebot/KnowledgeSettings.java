package io.knowledgebot;

import java.net.URI;
import java.util.Set;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("kb")
public record KnowledgeSettings(
        @NotNull URI chromaUrl,
        boolean demoEnabled,
        @DecimalMin("0.0") @DecimalMax("1.0") double retrievalThreshold,
        @NotNull URI publicOrigin,
        @NotNull @Valid OAuth oauth) {

    public record OAuth(boolean enabled, String clientId, String clientSecret, Set<Long> allowedIds) {
        public OAuth {
            allowedIds = allowedIds == null ? Set.of() : Set.copyOf(allowedIds);
        }
    }
}
