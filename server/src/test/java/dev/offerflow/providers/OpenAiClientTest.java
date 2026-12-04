package dev.offerflow.providers;

import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.parsing.*;
import dev.offerflow.recovery.RecoveryJournal;
import static dev.offerflow.providers.OpenAiFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OpenAiClientTest {
	private static ObjectNode input() {
		var request = JSON.createObjectNode();
		request.putArray("input").addObject().put("role", "user").put("content", "Synthetic input, never a real document.");
		return request;
	}

	@ParameterizedTest @ValueSource(strings = {"before-count", "after-count", "after-send"})
	void recoveryFenceNeverSendsAfterDenialAndDoesNotMakeAnAlreadySentCallFree(String boundary) throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			var blocked = new java.util.concurrent.atomic.AtomicBoolean("before-count".equals(boundary));
			var recovery = mock(RecoveryJournal.class);
			when(recovery.usageReconciliationRequired()).thenAnswer(invocation -> blocked.get());
			var usage = new UsageBudgetService(mock(UsageMapper.class), mock(JobMapper.class), mock(LocalUsageProcess.class), recovery);
			stub.respond(request -> {
				if (request.path().endsWith("/input_tokens")) {
					if ("after-count".equals(boundary)) blocked.set(true);
					return count(10);
				}
				blocked.set(true);
				return text("Synthetic delayed response", 6L).delayed(700);
			});
			var call = new ProviderCall(5_000, usage::fenceProtocolUsage);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.respond(input(), call))
				.satisfies(failure -> {
					assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.DISABLED);
					if ("after-send".equals(boundary)) assertThat(call.failureCharge(failure.chargedMicros())).isNull();
					else assertThat(call.failureCharge(failure.chargedMicros())).isZero();
				});
			assertThat(stub.count("/responses/input_tokens")).isEqualTo("before-count".equals(boundary) ? 0 : 1);
			assertThat(stub.count("/responses")).isEqualTo("after-send".equals(boundary) ? 1 : 0);
		}
	}

	@Test void disabledAndInvalidConfigurationNeverDispatchARequestOrFallBackToDemo() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var source = JSON.valueToTree(stub.settings());
			((ObjectNode) source).put("mode", "DISABLED");
			var disabled = JSON.treeToValue(source, OpenAiSettings.class);
			try (var client = new OpenAiClient(disabled, JSON)) {
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.respond(input(), new ProviderCall(() -> {})))
					.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.DISABLED));
			}
			for (var endpoint : new String[]{"http://localhost:9321/v1", "http://127.0.0.1:80/v1",
					"http://127.0.0.1:9321/v1?key=x", "https://example.invalid/v1"}) {
				var invalid = (ObjectNode) JSON.valueToTree(stub.settings());
				invalid.put("endpoint", endpoint);
				assertThatThrownBy(() -> new OpenAiClient(JSON.treeToValue(invalid, OpenAiSettings.class), JSON))
					.isInstanceOf(IllegalArgumentException.class);
			}
			var external = (ObjectNode) JSON.valueToTree(stub.settings());
			external.put("mode", "EXTERNAL").put("endpoint", "https://api.openai.com/v1");
			assertThatThrownBy(() -> JSON.treeToValue(external, OpenAiSettings.class).validate()).isInstanceOf(IllegalArgumentException.class);
			external.put("external_calls_approved", true).put("approval_reference", "SYNTHETIC_DECLARATION")
				.put("data_region", "SYNTHETIC_REGION_NO_GUARANTEE");
			assertThatCode(() -> JSON.treeToValue(external, OpenAiSettings.class).validate()).doesNotThrowAnyException();
			assertThat(stub.requests()).isEmpty();
			assertThat(stub.settings().toString()).doesNotContain("loopback-fixture-key");
			assertThat(stub.settings().reviewQuote(JSON).policyJson()).doesNotContain("api_key", "loopback-fixture-key");
		}
	}

	@Test void cachedUsageUsesTheFrozenOptionalRateAndMissingRatesOrDetailsRemainUnknown() throws Exception {
		try (var stub = new OpenAiFixture(); var priced = new OpenAiClient(stub.settings(), JSON);
				var unpriced = new OpenAiClient(stub.settings(null), JSON)) {
			var response = body(text("Synthetic response", 6L));
			assertThat(priced.responseMicros(response)).isEqualTo(51L);
			assertThat(unpriced.responseMicros(response)).isNull();
			assertThat(priced.responseMicros(body(text("Synthetic response", null)))).isNull();
			assertThat(priced.responseMicros(body(text("Synthetic response", 0L)))).isEqualTo(60L);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> priced.responseMicros(body(text("invalid cached count", 11L))));
			assertThat(stub.settings().reviewQuote(JSON).priceVersion()).isNotEqualTo(stub.settings(null).reviewQuote(JSON).priceVersion());
			var zero = (ObjectNode) JSON.valueToTree(stub.settings());
			zero.put("cached_input_million_micros", 0);
			var freeCache = JSON.treeToValue(zero, OpenAiSettings.class);
			freeCache.validate();
			assertThat(freeCache.responseEstimate(10, 5, 6)).isEqualTo(48L);
			assertThat(stub.requests()).isEmpty();
		}
	}

	@ParameterizedTest @ValueSource(strings = {"too-many", "rate-limit", "timeout", "malformed"})
	void aFailedFreeCountHasKnownZeroCostAndNeverReachesGeneration(String mode) throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			stub.respond(request -> {
				assertThat(request.path()).isEqualTo("/v1/responses/input_tokens");
				return switch (mode) {
					case "too-many" -> count(16385);
					case "rate-limit" -> count(10).status(429);
					case "timeout" -> count(10).delayed(1500);
					default -> Reply.json(Map.of("input_tokens", 10));
				};
			});
			var call = new ProviderCall(600, () -> {});
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.respond(input(), call))
				.satisfies(failure -> {
					assertThat(failure.chargedMicros()).isZero();
					assertThat(call.failureCharge(failure.chargedMicros())).isZero();
				});
			assertThat(stub.count("/responses/input_tokens")).isEqualTo(1);
			assertThat(stub.count("/responses")).isZero();
		}
	}

	@Test void aSentGenerationTimeoutRemainsUnknownAndThereIsNoInternalRetry() throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10) : text("late response", 0L).delayed(1500));
			var call = new ProviderCall(600, () -> {});
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.respond(input(), call))
				.satisfies(failure -> {
					assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.TIMEOUT_UNKNOWN);
					assertThat(call.failureCharge(failure.chargedMicros())).isNull();
				});
			assertThat(stub.count("/responses/input_tokens")).isEqualTo(1);
			assertThat(stub.count("/responses")).isEqualTo(1);
		}
	}

	@Test void cancellationBeforeDispatchClosesTheBillableSendGateEvenForALateInvocationThread() throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON);
				var pool = Executors.newSingleThreadExecutor()) {
			var inFence = new CountDownLatch(1);
			var release = new CountDownLatch(1);
			var call = new ProviderCall(() -> {
				inFence.countDown();
				try { assertThat(release.await(3, TimeUnit.SECONDS)).isTrue(); }
				catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new IllegalStateException(stopped); }
			});
			var pending = pool.submit(() -> client.respond(input(), call));
			assertThat(inFence.await(2, TimeUnit.SECONDS)).isTrue();
			assertThat(call.failureCharge(null)).isZero();
			release.countDown();
			assertThatThrownBy(() -> pending.get(3, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(ProviderFailure.class);
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void responseBodyIsBoundedAndRedirectsCannotForwardOriginalsOrCredentials() throws Exception {
		try (var stub = new OpenAiFixture(); var destination = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			var overhead = JSON.writeValueAsBytes(Map.of("padding", "")).length;
			var exact = Reply.json(Map.of("padding", "x".repeat(OpenAiSettings.MAX_RESPONSE_BYTES - overhead)));
			var oversized = Reply.json(Map.of("padding", "x".repeat(OpenAiSettings.MAX_RESPONSE_BYTES - overhead + 1)));
			assertThat(exact.body()).hasSize(OpenAiSettings.MAX_RESPONSE_BYTES);
			assertThat(oversized.body()).hasSize(OpenAiSettings.MAX_RESPONSE_BYTES + 1);
			assertThat(JSON.readTree(oversized.body()).isObject()).isTrue();
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10) : exact);
			assertThat(client.respond(input(), new ProviderCall(() -> {})).path("padding").asString())
				.hasSize(OpenAiSettings.MAX_RESPONSE_BYTES - overhead);
			stub.reset();
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10)
				: oversized);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.respond(input(), new ProviderCall(() -> {})))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INVALID_RESPONSE));
			stub.reset();
			stub.respond(request -> count(10).redirect(destination.endpoint().resolve("/v1/responses")));
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.respond(input(), new ProviderCall(() -> {})))
				.satisfies(failure -> assertThat(failure.chargedMicros()).isZero());
			assertThat(stub.requests()).hasSize(1);
			assertThat(destination.requests()).isEmpty();
		}
	}

	@Test void refusalsIncompleteAndInvalidUsageNeverBecomeEmptySuccess() throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			var refused = (ObjectNode) body(text("unused", 0L));
			((ObjectNode) refused.path("output").get(0).path("content").get(0)).remove("text");
			((ObjectNode) refused.path("output").get(0).path("content").get(0)).put("type", "refusal").put("refusal", "Synthetic refusal.");
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.outputText(refused, 60L))
				.satisfies(failure -> { assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.REFUSED); assertThat(failure.chargedMicros()).isEqualTo(60L); });
			var incomplete = (ObjectNode) body(text("partial", 0L));
			incomplete.put("status", "incomplete");
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.outputText(incomplete, 60L));
			((ObjectNode) incomplete.path("usage")).put("total_tokens", 999);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> client.responseMicros(incomplete));
		}
	}
}
