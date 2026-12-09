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
	@Test void onlyAnApprovedVersionedQwenTextContractCanBecomeExternalAndEveryApprovalIsConsentBound() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var settings = stub.externalDmxSettings();
			settings.validate();
			assertThat(settings.ready(DmxApiSettings.Channel.REVIEW)).isTrue();
			assertThat(settings.ready(DmxApiSettings.Channel.AUDIO)).isFalse();
			var quote = settings.reviewQuote(JSON);
			assertThat(quote.maximumUnits()).isEqualTo(300_000);
			assertThat(quote.scope()).isEqualTo("dmxapi");
			assertThat(quote.simulated()).isFalse();
			assertThat(settings.responseEstimate(10, 5, 0)).isNull();
			try (var client = client(settings)) {
				var media = new dev.offerflow.assets.AssetModels.Media(dev.offerflow.assets.AssetModels.Format.WAV,
					"a".repeat(64), 100, 1000L, null, null, null);
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
					client.transcribe(java.nio.file.Path.of("unapproved-original-must-not-be-read.wav"), media, new ProviderCall(() -> {})))
					.satisfies(failure -> {
						assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.DISABLED);
						assertThat(failure.chargedMicros()).isZero();
					});
			}
			var consent = settings.consent(DmxApiSettings.Channel.REVIEW, JSON);
			assertThatExceptionOfType(AppException.class).isThrownBy(() ->
				settings.requireConsent(DmxApiSettings.Channel.REVIEW, stub.dmxSettings().consent(DmxApiSettings.Channel.REVIEW, JSON), JSON));
			for (var field : new String[]{"approval_reference", "external_review_maximum_micros", "max_output_tokens",
				"request_budget_micros", "credential_source", "keychain_read_approved"}) {
				var changed = (ObjectNode) JSON.valueToTree(settings);
				switch (field) {
					case "approval_reference" -> changed.put(field, "SYNTHETIC_DIFFERENT_APPROVAL");
					case "external_review_maximum_micros" -> changed.put(field, 310_000);
					case "max_output_tokens" -> changed.put(field, 1024);
					case "credential_source" -> changed.put(field, "KEYCHAIN");
					case "keychain_read_approved" -> changed.put(field, true);
					default -> changed.put(field, 2_500_000);
				}
				var next = JSON.treeToValue(changed, DmxApiSettings.class);
				next.validate();
				assertThat(next.ready(DmxApiSettings.Channel.REVIEW)).isTrue();
				assertThatExceptionOfType(AppException.class).isThrownBy(() -> next.requireConsent(DmxApiSettings.Channel.REVIEW, consent, JSON))
					.satisfies(failure -> assertThat(failure.code()).isEqualTo("PROVIDER_POLICY_CHANGED"));
			}
			for (var field : new String[]{"review_contract_version", "approval_reference", "review_model", "external_review_maximum_micros",
				"max_output_tokens", "request_budget_micros", "owner_daily_budget_micros", "global_daily_budget_micros", "endpoint"}) {
				var invalid = (ObjectNode) JSON.valueToTree(settings);
				switch (field) {
					case "review_contract_version", "approval_reference", "review_model" -> invalid.put(field, "UNVERIFIED");
					case "endpoint" -> invalid.put(field, "https://www.dmxapi.cn/%76%31");
					case "max_output_tokens" -> invalid.put(field, 8193);
					default -> invalid.put(field, 1);
				}
				if ("approval_reference".equals(field)) invalid.put(field, "");
				var blocked = JSON.treeToValue(invalid, DmxApiSettings.class);
				assertThat(blocked.ready(DmxApiSettings.Channel.REVIEW)).as(field).isFalse();
				assertThat(blocked.capability(DmxApiSettings.Channel.REVIEW, JSON, false).policy()).isNull();
				assertThatIllegalArgumentException().isThrownBy(blocked::validate);
			}
			var revoked = (ObjectNode) JSON.valueToTree(settings);
			revoked.put("external_calls_approved", false);
			var blocked = JSON.treeToValue(revoked, DmxApiSettings.class);
			blocked.validate();
			try (var client = client(blocked)) {
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(textRequest(), new ProviderCall(() -> {})))
					.satisfies(failure -> assertThat(failure.chargedMicros()).isZero());
			}
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void thePreexistingLoopbackConsentBytesRemainUnchanged() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var legacy = JSON.readTree("""
				{"channel":"REVIEW","mode":"LOOPBACK","endpoint":"%s","model":"synthetic-chat-model","authentication":"BEARER",
				"billing_contract":"LOCAL_SYNTHETIC_FIXTURE_ONLY","fixture_input_million_micros":3000000,
				"fixture_cached_input_million_micros":1000000,"fixture_output_million_micros":9000000,
				"fixture_max_input_tokens":16384,"max_output_tokens":2048,"fixture_audio_maximum_micros":0,
				"limits":{"request_micros":1000000,"owner_daily_micros":20000000,"global_daily_micros":100000000}}
				""".formatted(stub.endpoint()));
			assertThat(stub.dmxSettings().consent(DmxApiSettings.Channel.REVIEW, JSON).policyId())
				.isEqualTo("dmxapi-" + dev.offerflow.common.RequestHash.of(JSON, legacy).substring(0, 40));
		}
	}

	@Test void approvedTextUsesFixedParametersOnlyOneSendAndNeverTreatsObservedUsageOrCostAsSettlement() throws Exception {
		try (var stub = new OpenAiFixture(); var client = stub.externalDmxClient(stub.externalDmxSettings())) {
			stub.respond(request -> qwenChat("synthetic business JSON"));
			var call = new ProviderCall(() -> {});
			var response = client.chat(textRequest(), call);
			assertThat(client.outputText(response, client.responseMicros(response))).isEqualTo("synthetic business JSON");
			assertThat(response.path("usage").path("prompt_tokens").intValue()).isEqualTo(10);
			assertThat(response.path("usage").path("completion_tokens").intValue()).isEqualTo(5);
			assertThat(client.responseMicros(response)).isNull();
			assertThat(stub.requests()).singleElement().satisfies(request -> {
				assertThat(request.path()).isEqualTo("/v1/chat/completions");
				assertThat(request.authorization()).isEqualTo("Bearer synthetic-external-contract-token");
				assertThat(request.json()).isEqualTo(JSON.readTree("""
					{"messages":[{"role":"system","content":"Return one JSON business decision."},{"role":"user","content":"Synthetic selected text."}],
					"model":"qwen-plus","max_tokens":2048,"stream":false,"n":1,"enable_thinking":false,"enable_search":false,
					"response_format":{"type":"json_object"}}
					"""));
			});
			assertThatIllegalStateException().isThrownBy(() -> client.chat(textRequest(), call));
			assertThat(stub.requests()).hasSize(1);
			for (var field : new String[]{"tools", "n", "enable_thinking", "enable_search", "model", "response_format"}) {
				var invalid = textRequest().put(field, "override");
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(invalid, new ProviderCall(() -> {})))
					.satisfies(failure -> assertThat(failure.chargedMicros()).isZero());
			}
			var media = textRequest();
			((ObjectNode) media.path("messages").get(1)).putArray("content").addObject().put("type", "image_url");
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(media, new ProviderCall(() -> {})));
			assertThat(stub.requests()).hasSize(1);
			var overhead = stub.requests().getFirst().body().length - "Synthetic selected text.".getBytes(StandardCharsets.UTF_8).length;
			var exact = textRequest();
			var content = "x".repeat(DmxApiSettings.TEXT_MAX_REQUEST_BYTES - overhead);
			((ObjectNode) exact.path("messages").get(1)).put("content", content);
			client.chat(exact, new ProviderCall(() -> {}));
			assertThat(stub.requests().getLast().body()).hasSize(DmxApiSettings.TEXT_MAX_REQUEST_BYTES);
			var oversized = exact.deepCopy();
			((ObjectNode) oversized.path("messages").get(1)).put("content", content + "x");
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.chat(oversized, new ProviderCall(() -> {})))
				.satisfies(failure -> {
					assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INPUT_TOO_LARGE);
					assertThat(failure.chargedMicros()).isZero();
				});
			assertThat(stub.requests()).hasSize(2);
		}
	}

	@Test void externalUsageRejectsEveryNonzeroOrWronglyTypedPlaceholderAndUnknownUsageWithoutEchoingIt() throws Exception {
		try (var stub = new OpenAiFixture(); var client = client(stub.externalDmxSettings())) {
			var paths = new java.util.ArrayList<String>(java.util.List.of("input_tokens", "output_tokens",
				"claude_cache_creation_5_m_tokens", "claude_cache_creation_1_h_tokens"));
			for (var group : java.util.List.of("prompt_tokens_details", "completion_tokens_details")) {
				for (var field : java.util.List.of("text_tokens", "audio_tokens", "image_tokens")) paths.add(group + "." + field);
			}
			for (var path : paths) {
				for (var wrong : java.util.List.of("1", "\"0\"", "null", "false")) {
					var response = (ObjectNode) body(qwenChat("synthetic"));
					var usage = (ObjectNode) response.path("usage");
					var parts = path.split("\\.");
					var group = parts.length == 1 ? usage : (ObjectNode) usage.path(parts[0]);
					group.set(parts[parts.length - 1], JSON.readTree(wrong));
					assertThatExceptionOfType(ProviderFailure.class).as(path + ": " + wrong).isThrownBy(() -> client.responseMicros(response))
						.satisfies(failure -> {
							assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INVALID_RESPONSE);
							assertThat(failure.chargedMicros()).isNull();
						});
				}
			}
			for (var field : new String[]{"input_tokens_details", "cost", "synthetic-external-contract-token"}) {
				var response = (ObjectNode) body(qwenChat("synthetic"));
				((ObjectNode) response.path("usage")).putObject(field).put("untrusted", "synthetic-external-contract-token");
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.responseMicros(response))
					.satisfies(failure -> {
						assertThat(failure.toString()).doesNotContain("synthetic-external-contract-token");
						assertThat(failure.chargedMicros()).isNull();
					});
			}
			for (var group : new String[]{"prompt_tokens_details", "completion_tokens_details"}) {
				var response = (ObjectNode) body(qwenChat("synthetic"));
				((ObjectNode) response.path("usage").path(group)).put("accepted_prediction_tokens", 0);
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.responseMicros(response));
			}
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void externalPrimaryCountersAndNoThinkingSearchOrNativeToolsRemainStrictWithoutAliasesOverwritingThem() throws Exception {
		try (var stub = new OpenAiFixture(); var client = client(stub.externalDmxSettings())) {
			for (var counts : new int[][]{{10, 5, 14}, {10, 5, 16}, {10, 2049, 2059}, {140001, 5, 140006}}) {
				var response = (ObjectNode) body(qwenChat("synthetic"));
				((ObjectNode) response.path("usage")).put("prompt_tokens", counts[0]).put("completion_tokens", counts[1]).put("total_tokens", counts[2]);
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.responseMicros(response));
			}
			var reasoning = (ObjectNode) body(qwenChat("synthetic"));
			((ObjectNode) reasoning.path("usage").path("completion_tokens_details")).put("reasoning_tokens", 1);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.responseMicros(reasoning));
			for (var field : new String[]{"reasoning_content", "search_results", "annotations", "audio", "tool_calls", "function_call"}) {
				var response = (ObjectNode) body(qwenChat("synthetic"));
				((ObjectNode) response.path("choices").get(0).path("message")).putObject(field);
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.outputText(response, null))
					.satisfies(failure -> assertThat(failure.chargedMicros()).isNull());
			}
			var base = (ObjectNode) body(qwenChat("synthetic"));
			var usage = (ObjectNode) base.path("usage");
			for (var field : new String[]{"input_tokens", "output_tokens", "claude_cache_creation_5_m_tokens",
				"claude_cache_creation_1_h_tokens", "input_tokens_details", "cost"}) usage.remove(field);
			for (var group : new String[]{"prompt_tokens_details", "completion_tokens_details"}) {
				for (var field : new String[]{"text_tokens", "audio_tokens", "image_tokens"}) ((ObjectNode) usage.path(group)).remove(field);
			}
			assertThat(client.responseMicros(base)).isNull();
			base.remove("usage");
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.responseMicros(base));
			assertThat(stub.requests()).isEmpty();
		}
	}

	static ObjectNode textRequest() {
		var request = JSON.createObjectNode();
		var messages = request.putArray("messages");
		messages.addObject().put("role", "system").put("content", "Return one JSON business decision.");
		messages.addObject().put("role", "user").put("content", "Synthetic selected text.");
		return request;
	}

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
