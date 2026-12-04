package dev.offerflow.providers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.*;

public record ProviderConsent(@NotNull OpenAiSettings.Mode mode,
	@NotNull @Pattern(regexp = "(?:openai|dmxapi)-[0-9a-f]{40}") String policyId) {
	@JsonIgnore @AssertTrue public boolean isEnabledMode() {
		return mode == OpenAiSettings.Mode.LOOPBACK || mode == OpenAiSettings.Mode.EXTERNAL;
	}
}
