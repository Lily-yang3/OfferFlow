package dev.offerflow.providers;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.common.AppException;
import static dev.offerflow.providers.OpenAiFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DmxApiClientTest {
	@Test void credentialSelectionIsLazyInDisabledExternalAndLoopbackModes() throws Exception {
		try (var stub = new OpenAiFixture()) {
			for (var mode : OpenAiSettings.Mode.values()) {
				for (var source : DmxApiSettings.CredentialSource.values()) {
					var value = (ObjectNode) JSON.valueToTree(stub.dmxSettings());
					value.put("mode", mode.name()).put("credential_source", source.name());
					if (mode != OpenAiSettings.Mode.LOOPBACK) value.put("endpoint", "https://www.dmxapi.cn/v1");
					var settings = JSON.treeToValue(value, DmxApiSettings.class);
					settings.validate();
					var keychain = mock(KeychainCredential.class);
					var credentials = new DmxApiCredentials(settings, keychain,
						() -> { throw new AssertionError("A blocked or loopback channel must not read an environment key"); });
					if (mode == OpenAiSettings.Mode.LOOPBACK) {
						assertThat(credentials.authorization(DmxApiSettings.Channel.REVIEW, new ProviderCall(() -> {})))
							.isEqualTo("Bearer dmxapi-local-synthetic-fixture-only");
						assertThat(settings.policy(DmxApiSettings.Channel.REVIEW).toString()).doesNotContain("API_KEY");
					} else {
						assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
							credentials.authorization(DmxApiSettings.Channel.REVIEW, new ProviderCall(() -> {})))
							.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.DISABLED));
					}
					verifyNoInteractions(keychain);
				}
			}
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void selectedEnvironmentCredentialIsExactAndNeverFallsBackToKeychain() {
		var settings = mock(DmxApiSettings.class);
		when(settings.mode()).thenReturn(OpenAiSettings.Mode.EXTERNAL);
		when(settings.credentialSource()).thenReturn(DmxApiSettings.CredentialSource.ENV);
		var keychain = mock(KeychainCredential.class);
		var credentials = new DmxApiCredentials(settings, keychain, () -> "synthetic-env-token+/==");
		var call = new ProviderCall(() -> {});
		assertThat(credentials.authorization(DmxApiSettings.Channel.REVIEW, call)).isEqualTo("Bearer synthetic-env-token+/==");
		assertThat(credentials.authorization(DmxApiSettings.Channel.AUDIO, call)).isEqualTo("synthetic-env-token+/==");
		assertThat(credentials.toString()).doesNotContain("synthetic-env-token");
		for (var value : new String[]{null, "", "short", " synthetic-env-token", "synthetic-env-token ",
			"synthetic-env-token\n", "\"synthetic-env-token\"", "${synthetic-env-token}", "x".repeat(4097)}) {
			var invalid = new DmxApiCredentials(settings, keychain, () -> value);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
				invalid.authorization(DmxApiSettings.Channel.REVIEW, new ProviderCall(() -> {})))
				.satisfies(failure -> {
					assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.CREDENTIAL_UNAVAILABLE);
					assertThat(failure.chargedMicros()).isZero();
					assertThat(failure.toString()).doesNotContain("synthetic-env-token");
					assertThat(failure.getCause()).isNull();
				});
		}
		var unavailable = new DmxApiCredentials(settings, keychain, () -> { throw new IllegalStateException("synthetic-env-token"); });
		assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
			unavailable.authorization(DmxApiSettings.Channel.REVIEW, call))
			.satisfies(failure -> {
				assertThat(failure.toString()).doesNotContain("synthetic-env-token");
				assertThat(failure.getCause()).isNull();
			});
		verifyNoInteractions(keychain);
	}

	@Test void selectedKeychainDoesNotReadOrFallbackToEnvironment() {
		var settings = mock(DmxApiSettings.class);
		when(settings.mode()).thenReturn(OpenAiSettings.Mode.EXTERNAL);
		when(settings.credentialSource()).thenReturn(DmxApiSettings.CredentialSource.KEYCHAIN);
		when(settings.keychainReadApproved()).thenReturn(true);
		var keychain = mock(KeychainCredential.class);
		var call = new ProviderCall(() -> {});
		when(keychain.read(true, call)).thenReturn("synthetic-keychain-token")
			.thenThrow(new KeychainCredential.Failure(KeychainCredential.Reason.ACCESS_DENIED));
		var credentials = new DmxApiCredentials(settings, keychain,
			() -> { throw new AssertionError("Selected Keychain must not access the env key"); });
		assertThat(credentials.authorization(DmxApiSettings.Channel.REVIEW, call)).isEqualTo("Bearer synthetic-keychain-token");
		assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> credentials.authorization(DmxApiSettings.Channel.REVIEW, call))
			.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.CREDENTIAL_UNAVAILABLE));
		verify(keychain, times(2)).read(true, call);
	}

	@Test void bindingAndBeanCreationDoNotFetchEnvironmentSecrets() {
		var properties = new MapConfigurationPropertySource();
		var binder = new Binder(properties);
		var defaults = binder.bindOrCreate("offerflow.dmxapi", Bindable.of(DmxApiSettings.class));
		defaults.validate();
		assertThat(defaults.credentialSource()).isEqualTo(DmxApiSettings.CredentialSource.KEYCHAIN);
		properties.put("offerflow.dmxapi.credential-source", "ENV");
		var settings = binder.bindOrCreate("offerflow.dmxapi", Bindable.of(DmxApiSettings.class));
		settings.validate();
		assertThat(settings.credentialSource()).isEqualTo(DmxApiSettings.CredentialSource.ENV);
		var environment = mock(org.springframework.core.env.Environment.class);
		try (var client = new DmxApiConfiguration().dmxApiClient(settings, JSON, environment)) {
			assertThat(settings.toString()).contains("credentials=REDACTED");
			assertThat(settings.capability(DmxApiSettings.Channel.REVIEW, JSON, false).enabled()).isFalse();
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(JSON.createObjectNode(), new ProviderCall(() -> {})));
			verifyNoInteractions(environment);
		}
	}

	@Test void disabledAndExternalProfilesCannotReachTransportOrCredentialsEvenWithFlagsAndBudgets() throws Exception {
		try (var stub = new OpenAiFixture(); var transport = mockConstruction(ProviderHttp.class)) {
			for (var mode : new OpenAiSettings.Mode[]{OpenAiSettings.Mode.DISABLED, OpenAiSettings.Mode.EXTERNAL}) {
				var value = (ObjectNode) JSON.valueToTree(stub.dmxSettings());
				value.put("mode", mode.name()).put("endpoint", "https://www.dmxapi.cn/v1").put("keychain_read_approved", true);
				var settings = JSON.treeToValue(value, DmxApiSettings.class);
				settings.validate();
				try (var client = client(settings)) {
					var call = new ProviderCall(() -> {});
					assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(JSON.createObjectNode(), call))
						.satisfies(failure -> {
							assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.DISABLED);
							assertThat(call.failureCharge(failure.chargedMicros())).isZero();
						});
					var media = new dev.offerflow.assets.AssetModels.Media(dev.offerflow.assets.AssetModels.Format.WAV,
						"a".repeat(64), 100, 1000L, null, null, null);
					assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
						client.transcribe(java.nio.file.Path.of("synthetic-original-must-not-be-read.wav"), media, new ProviderCall(() -> {})))
						.satisfies(failure -> {
							assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.DISABLED);
							assertThat(failure.chargedMicros()).isZero();
						});
					for (var channel : DmxApiSettings.Channel.values()) {
						var capability = settings.capability(channel, JSON, true);
						assertThat(capability.enabled()).isFalse();
						assertThat(capability.policy()).isNull();
						assertThat(capability.unavailableReason()).isEqualTo(mode == OpenAiSettings.Mode.DISABLED
							? DmxApiSettings.Unavailable.DISABLED : DmxApiSettings.Unavailable.CONTRACT_UNVERIFIED);
					}
					verifyNoInteractions(transport.constructed().getLast());
				}
			}
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void endpointAndFrozenChannelPolicyCannotBeChangedUnderOldConsent() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var settings = stub.dmxSettings();
			var review = settings.consent(DmxApiSettings.Channel.REVIEW, JSON);
			var audio = settings.consent(DmxApiSettings.Channel.AUDIO, JSON);
			assertThat(review).isNotEqualTo(audio);
			assertThatExceptionOfType(AppException.class).isThrownBy(() ->
				settings.requireConsent(DmxApiSettings.Channel.AUDIO, review, JSON))
				.satisfies(failure -> assertThat(failure.code()).isEqualTo("PROVIDER_POLICY_CHANGED"));
			var changed = (ObjectNode) JSON.valueToTree(settings);
			changed.put("fixture_input_million_micros", 4_000_000);
			var next = JSON.treeToValue(changed, DmxApiSettings.class);
			assertThatExceptionOfType(AppException.class).isThrownBy(() -> next.requireConsent(DmxApiSettings.Channel.REVIEW, review, JSON));
			assertThat(next.reviewQuote(JSON).scope()).isEqualTo(settings.reviewQuote(JSON).scope());
			for (var url : new String[]{"http://localhost:6553/v1", "http://127.0.0.1:6553/v1?x=1",
				"http://user@127.0.0.1:6553/v1", "http://127.0.0.1:80/v1", "https://www.dmxapi.cn.evil.invalid/v1"}) {
				changed.put("endpoint", url);
				assertThatIllegalArgumentException().isThrownBy(() -> JSON.treeToValue(changed, DmxApiSettings.class).validate());
			}
			changed.put("mode", "EXTERNAL").put("endpoint", "https://www.dmxapi.com/v1");
			assertThatIllegalArgumentException().isThrownBy(() -> JSON.treeToValue(changed, DmxApiSettings.class).validate());
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void chatHasExactlyOneBillableRouteAndFrozenNonStreamingParametersWithoutAFreeCount() throws Exception {
		try (var stub = new OpenAiFixture(); var client = client(stub.dmxSettings())) {
			stub.respond(request -> Reply.json(chatReply("synthetic-content")));
			var request = JSON.createObjectNode().put("model", "not-the-frozen-model").put("stream", true).put("max_tokens", 99999);
			request.putArray("messages").addObject().put("role", "user").put("content", "synthetic input");
			var result = client.chat(request, new ProviderCall(() -> {}));
			assertThat(client.outputText(result, client.responseMicros(result))).isEqualTo("synthetic-content");
			assertThat(client.responseMicros(result)).isEqualTo(75L);
			assertThat(stub.requests()).hasSize(1);
			var sent = stub.requests().getFirst();
			assertThat(sent.path()).isEqualTo("/v1/chat/completions");
			assertThat(sent.authorization()).isEqualTo("Bearer dmxapi-local-synthetic-fixture-only");
			assertThat(sent.json().path("model").asString()).isEqualTo("synthetic-chat-model");
			assertThat(sent.json().path("max_tokens").intValue()).isEqualTo(2048);
			assertThat(sent.json().path("stream").booleanValue()).isFalse();
		}
	}

	@Test void usageKeepsUnsupportedTotalsAndMissingRatesUnknownAndRejectsImpossibleAmounts() throws Exception {
		try (var stub = new OpenAiFixture(); var client = client(stub.dmxSettings())) {
			var response = chatReply("synthetic");
			((ObjectNode) response.path("usage").path("prompt_tokens_details")).put("cached_tokens", 4);
			assertThat(client.responseMicros(response)).isEqualTo(67L);
			var settings = (ObjectNode) JSON.valueToTree(stub.dmxSettings());
			settings.putNull("fixture_cached_input_million_micros");
			try (var unpriced = client(JSON.treeToValue(settings, DmxApiSettings.class))) {
				assertThat(unpriced.responseMicros(response)).isNull();
			}
			((ObjectNode) response.path("usage")).put("total_tokens", 16);
			assertThat(client.responseMicros(response)).isNull();
			((ObjectNode) response.path("usage")).put("total_tokens", 14);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.responseMicros(response));
			response.remove("usage");
			assertThat(client.responseMicros(response)).isNull();
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void nativeToolsMalformedRefusalAndBodyErrorsCannotMasqueradeAsAChatDecision() throws Exception {
		try (var stub = new OpenAiFixture(); var client = client(stub.dmxSettings())) {
			for (var field : new String[]{"tool_calls", "function_call", "refusal"}) {
				var invalid = chatReply("synthetic");
				((ObjectNode) invalid.path("choices").get(0).path("message")).putArray(field);
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.outputText(invalid, 75L))
					.satisfies(failure -> {
						assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INVALID_RESPONSE);
						assertThat(failure.chargedMicros()).isEqualTo(75L);
					});
			}
			var error = chatReply("synthetic");
			error.putObject("error").put("message", "untrusted provider text");
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.outputText(error, 75L));
			var refusal = chatReply("synthetic");
			((ObjectNode) refusal.path("choices").get(0).path("message")).put("refusal", "synthetic refusal");
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.outputText(refusal, 75L))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.REFUSED));
		}
	}

	@Test void preSendFenceIsKnownZeroAndTimeoutAfterSendIsUnknownWithoutAutomaticRetry() throws Exception {
		try (var stub = new OpenAiFixture(); var client = client(stub.dmxSettings())) {
			var fenced = new ProviderCall(() -> { throw new ProviderFailure(ProviderFailure.Problem.SOURCE_UNAVAILABLE); });
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(JSON.createObjectNode(), fenced))
				.satisfies(failure -> assertThat(fenced.failureCharge(failure.chargedMicros())).isZero());
			assertThat(stub.requests()).isEmpty();
			var received = new java.util.concurrent.CountDownLatch(1);
			stub.respond(request -> { received.countDown(); return Reply.json(chatReply("delayed")).delayed(1000); });
			var call = new ProviderCall(300, () -> {});
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(JSON.createObjectNode(), call))
				.satisfies(failure -> assertThat(call.failureCharge(failure.chargedMicros())).isNull());
			assertThat(received.getCount()).isZero();
			assertThat(stub.requests()).hasSize(1);
		}
	}

	@Test void validJsonBodyBoundaryAndIndependentRedirectDestinationAreEnforced() throws Exception {
		try (var stub = new OpenAiFixture(); var destination = new OpenAiFixture(); var client = client(stub.dmxSettings())) {
			var padding = OpenAiSettings.MAX_RESPONSE_BYTES - "{\"padding\":\"\"}".length();
			var exact = ("{\"padding\":\"" + "x".repeat(padding) + "\"}").getBytes(StandardCharsets.UTF_8);
			stub.respond(request -> new Reply(200, "application/json", exact, 0));
			assertThat(client.chat(JSON.createObjectNode(), new ProviderCall(() -> {})).path("padding").asString()).hasSize(padding);
			var over = ("{\"padding\":\"" + "x".repeat(padding + 1) + "\"}").getBytes(StandardCharsets.UTF_8);
			stub.respond(request -> new Reply(200, "application/json", over, 0));
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(JSON.createObjectNode(), new ProviderCall(() -> {})))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INVALID_RESPONSE));
			stub.respond(request -> Reply.json(chatReply("redirect")).redirect(destination.endpoint().resolve("/v1/chat/completions")));
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(JSON.createObjectNode(), new ProviderCall(() -> {})))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.REJECTED));
			assertThat(destination.requests()).isEmpty();
			assertThat(stub.requests()).hasSize(3);
		}
	}

	static DmxApiClient client(DmxApiSettings settings) {
		return new DmxApiClient(settings, JSON, new DmxApiCredentials(settings,
			new KeychainCredential(() -> { throw new AssertionError("This test must never access any credential process"); }),
			() -> { throw new AssertionError("This test must never access an environment credential"); }));
	}
	static ObjectNode chatReply(String content) {
		return (ObjectNode) body(OpenAiFixture.chat(content, 0L));
	}
}
