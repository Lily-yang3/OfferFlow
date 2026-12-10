package dev.offerflow.providers;

import java.net.URI;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import jakarta.validation.Validation;
import dev.offerflow.agents.AgentModels;
import dev.offerflow.common.AppException;
import dev.offerflow.evidence.EvidenceModels;
import dev.offerflow.parsing.*;
import dev.offerflow.plans.PlanModels;
import static dev.offerflow.providers.OpenAiFixture.JSON;
import static org.assertj.core.api.Assertions.*;

class ProviderConsentTest {
	@Test void localAsrUsesItsOwnConsentAndCannotBeSelectedAsAReviewModel() throws Exception {
		try (var stub = new OpenAiFixture(); var factory = Validation.buildDefaultValidatorFactory()) {
			var policy = "local-" + "a".repeat(40);
			var valid = new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS, null, ProviderChoice.LOCAL_ASR, true, null, policy);
			assertThat(factory.getValidator().validate(valid)).isEmpty();
			assertThat(JSON.valueToTree(valid).has("provider_consent")).isFalse();
			for (var invalid : java.util.List.of(
				new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS, null, ProviderChoice.LOCAL_ASR, true, null),
				new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS, null, ProviderChoice.LOCAL_ASR, true, stub.settings().consent(JSON), policy),
				new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS, true, ProviderChoice.LOCAL_ASR, null, null, policy),
				new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS, true, null, null, null, policy))) {
				assertThat(factory.getValidator().validate(invalid)).isNotEmpty();
			}
			var context = OpenAiReviewTest.context(stub.settings());
			assertThat(factory.getValidator().validate(new AgentModels.Create(UUID.randomUUID(), UUID.randomUUID(), context.input(),
				AgentModels.Scenario.SUCCESS, null, ProviderChoice.LOCAL_ASR, true, null))).isNotEmpty();
			assertThatExceptionOfType(AppException.class).isThrownBy(ProviderChoice.LOCAL_ASR::reviewVersion);
			assertThat(ProviderChoice.acknowledged(ProviderChoice.LOCAL_ASR, null, true)).isTrue();
			assertThat(stub.requests()).isEmpty();
		}
	}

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
			var dmx = stub.dmxSettings().consent(DmxApiSettings.Channel.REVIEW, JSON);
			assertThat(validator.getValidator().validate(new AgentModels.Create(UUID.randomUUID(), UUID.randomUUID(), context.input(),
				AgentModels.Scenario.SUCCESS, null, ProviderChoice.DMXAPI, true, dmx))).isEmpty();
			assertThat(validator.getValidator().validate(new ParsingModels.Create(4L, ParsingModels.Scenario.SUCCESS,
				true, ProviderChoice.DMXAPI, null, null))).isNotEmpty();
			assertThat(stub.requests()).isEmpty();
		}
	}

	@ParameterizedTest(name = "{0} preserves {2}")
	@MethodSource("sourceAcknowledgements")
	void sourceAcknowledgementsSurviveJsonBindingWithoutBeingHiddenByValidationGetters(Class<?> type, String prefix, String field) {
		try (var factory = Validation.buildDefaultValidatorFactory()) {
			var body = prefix + "\"" + field + "\":true}";
			var request = JSON.readValue(body, type);
			assertThat(JSON.writeValueAsString(request)).isEqualTo(body);
			assertThat(factory.getValidator().validate(request)).isEmpty();
			assertThat(factory.getValidator().validate(JSON.readValue(prefix + "\"" + field + "\":false}", type))).isNotEmpty();
			assertThat(factory.getValidator().validate(JSON.readValue(prefix + "\"demo_acknowledged\":true,\"source_acknowledged\":true}", type))).isNotEmpty();
		}
	}

	static Stream<Arguments> sourceAcknowledgements() {
		var id = "00000000-0000-0000-0000-000000000001";
		var evidence = "{\"parse_id\":\"" + id + "\",\"asset_version\":4,\"parse_job_version\":3,\"document_version\":0,";
		var plan = "{\"analysis_id\":\"" + id + "\",\"analysis_version\":1,\"input_id\":\"" + id
			+ "\",\"proposal_action_id\":\"" + id + "\",\"calendar_revision\":0,";
		return Stream.of("demo_acknowledged", "source_acknowledged").flatMap(field -> Stream.of(
			Arguments.of(EvidenceModels.Import.class, evidence, field), Arguments.of(PlanModels.Create.class, plan, field)));
	}

	public static OpenAiSettings external(OpenAiSettings local) {
		return new OpenAiSettings(OpenAiSettings.Mode.EXTERNAL, URI.create("https://api.openai.com/v1"),
			"synthetic-not-an-external-key", local.transcriptionModel(), local.responseModel(), local.priceLabel(),
			local.audioMinuteMicros(), local.inputMillionMicros(), local.cachedInputMillionMicros(), local.outputMillionMicros(),
			local.maxInputTokens(), local.maxOutputTokens(), local.requestBudgetMicros(), local.ownerDailyBudgetMicros(), local.globalDailyBudgetMicros(),
			true, "SYNTHETIC_OFFLINE_POLICY_TEST_NOT_EXECUTION_APPROVAL", "SYNTHETIC_REGION_DECLARATION");
	}
}
