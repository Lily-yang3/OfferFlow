package dev.offerflow.providers;

import java.net.URI;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import jakarta.validation.Validation;
import dev.offerflow.agents.AgentModels;
import dev.offerflow.common.AppException;
import dev.offerflow.parsing.*;
import static dev.offerflow.providers.OpenAiFixture.JSON;
import static org.assertj.core.api.Assertions.*;

class ProviderConsentTest {
	@Test void consentBindsModeAndTheWholeNonSecretPricePolicyRatherThanADeployTimeBoolean() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var local = stub.settings();
			var external = external(local);
			external.validate();
			var consent = local.consent(JSON);
			assertThat(consent.policyId()).isEqualTo(local.reviewQuote(JSON).priceVersion());
			assertThatExceptionOfType(AppException.class).isThrownBy(() -> external.requireConsent(consent, JSON))
				.satisfies(failure -> assertThat(failure.code()).isEqualTo("PROVIDER_POLICY_CHANGED"));
			assertThatExceptionOfType(AppException.class).isThrownBy(() -> local.requireConsent(
				new ProviderConsent(OpenAiSettings.Mode.EXTERNAL, consent.policyId()), JSON));
			assertThatExceptionOfType(AppException.class).isThrownBy(() -> stub.settings(0L).requireConsent(consent, JSON));
			assertThatCode(() -> local.requireConsent(consent, JSON)).doesNotThrowAnyException();
			assertThat(JSON.writeValueAsString(consent)).doesNotContain(local.apiKey(), "api_key");
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void legacyDemoInputsAndQuotesKeepTheirExactSerializedShapeAndCannotCarryProtocolConsent() throws Exception {
		try (var stub = new OpenAiFixture(); var validator = Validation.buildDefaultValidatorFactory()) {
			var parsing = new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS, true);
			assertThat(JSON.writeValueAsString(parsing)).isEqualTo("{\"asset_version\":4,\"scenario\":\"SUCCESS\",\"demo_acknowledged\":true}");
			var context = OpenAiReviewTest.context(stub.settings());
			var demo = new AgentModels.Create(context.run().applicationId(), context.run().interviewId(), context.input(),
				AgentModels.Scenario.SUCCESS, true);
			var serialized = JSON.valueToTree(demo);
			assertThat(serialized.size()).isEqualTo(5);
			assertThat(serialized.has("provider")).isFalse(); assertThat(serialized.has("provider_consent")).isFalse();
			assertThat(serialized.has("real_acknowledged")).isFalse();
			var resume = JSON.valueToTree(new AgentModels.Resume(1L, context.input(), true));
			assertThat(resume.size()).isEqualTo(3);
			assertThat(resume.has("provider_consent")).isFalse(); assertThat(resume.has("real_acknowledged")).isFalse();
			assertThat(JSON.writeValueAsString(new UsageModels.Quote("DEMO_CREDIT", "demo-units-v1", 1_000_000L, 1)))
				.isEqualTo("{\"currency\":\"DEMO_CREDIT\",\"price_version\":\"demo-units-v1\",\"unit_price_micros\":1000000,\"maximum_units\":1}");
			var consent = stub.settings().consent(JSON);
			assertThat(validator.getValidator().validate(new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS,
				null, ProviderChoice.OPENAI, true, null))).isNotEmpty();
			assertThat(validator.getValidator().validate(new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS,
				true, null, null, consent))).isNotEmpty();
			assertThat(validator.getValidator().validate(new AgentModels.Resume(1L, context.input(), null, true, null))).isNotEmpty();
			assertThat(validator.getValidator().validate(new AgentModels.Create(UUID.randomUUID(), UUID.randomUUID(), context.input(),
				AgentModels.Scenario.SUCCESS, null, ProviderChoice.OPENAI, true, consent))).isEmpty();
			assertThat(stub.requests()).isEmpty();
		}
	}

	public static OpenAiSettings external(OpenAiSettings local) {
		return new OpenAiSettings(OpenAiSettings.Mode.EXTERNAL, URI.create("https://api.openai.com/v1"),
			"synthetic-not-an-external-key", local.transcriptionModel(), local.responseModel(), local.priceLabel(),
			local.audioMinuteMicros(), local.inputMillionMicros(), local.cachedInputMillionMicros(), local.outputMillionMicros(),
			local.maxInputTokens(), local.maxOutputTokens(), local.requestBudgetMicros(), local.ownerDailyBudgetMicros(), local.globalDailyBudgetMicros(),
			true, "SYNTHETIC_OFFLINE_POLICY_TEST_NOT_EXECUTION_APPROVAL", "SYNTHETIC_REGION_DECLARATION");
	}
}
