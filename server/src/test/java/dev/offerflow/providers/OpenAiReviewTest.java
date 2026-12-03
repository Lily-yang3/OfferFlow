package dev.offerflow.providers;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.agents.*;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.assets.AssetService;
import static dev.offerflow.providers.OpenAiFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OpenAiReviewTest {
	@Test void nativeCallsAndOpaqueReasoningRoundTripWithTheExactToolReceiptAndNoWriteTools() throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			var review = new OpenAiReview(stub.settings(), client, mock(OriginalInputs.class), mock(AssetService.class), JSON);
			var context = context(stub.settings());
			var nativeReply = (ObjectNode) body(text("unused", 0L));
			var output = nativeReply.putArray("output");
			output.addObject().put("type", "reasoning").put("id", "rs_synthetic").put("encrypted_content", "synthetic-opaque-state").putArray("summary");
			output.addObject().put("type", "function_call").put("id", "fc_synthetic").put("call_id", "call_synthetic")
				.put("name", "get_case_context").put("arguments", "{}").put("status", "completed");
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10) : Reply.json(nativeReply));
			var first = review.request(context, new ProviderCall(() -> {}));
			var decision = JSON.readValue(first.content(), Decision.class);
			AgentRules.decision(decision, OpenAiSettings.REVIEW_VERSION, true);
			review.validateState(first.providerState(), decision);
			assertThat(decision.tools()).containsExactly(new ToolRequest("get_case_context", JSON.createObjectNode()));
			var protocol = stub.requests().getFirst().json();
			assertThat(protocol.path("tools").valueStream().map(item -> item.path("name").asString()).toList()).containsExactlyElementsOf(AgentRules.TOOLS);
			assertThat(protocol.path("tools")).allSatisfy(tool -> {
				assertThat(tool.path("strict").booleanValue()).isTrue();
				assertThat(tool.path("parameters").path("additionalProperties").booleanValue()).isFalse();
			});
			var model = action(context, Kind.MODEL, 1, null, null, first.content(), first.providerState());
			var tool = action(context, Kind.TOOL, 2, model.id(), 0, "{\"fixture\":\"unchanged read-only result\"}", null);
			var continued = new ModelContext(context.run(), context.input(), context.sources(), context.missingInformation(),
				context.limitations(), List.of(model, tool));
			stub.reset();
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10)
				: text("{\"kind\":\"CONTINUE\",\"tools\":null,\"report\":null,\"missing_information\":null,\"summary\":\"Synthetic next step\"}", 0L));
			var next = review.request(continued, new ProviderCall(() -> {}));
			var history = stub.requests().getFirst().json().path("input");
			assertThat(history.get(1)).isEqualTo(nativeReply.path("output").get(0));
			assertThat(history.get(2)).isEqualTo(nativeReply.path("output").get(1));
			assertThat(history.get(3).path("call_id").asString()).isEqualTo("call_synthetic");
			assertThat(history.get(3).path("output").asString()).isEqualTo(tool.responseJson());
			assertThat(stub.requests().getFirst().json().has("previous_response_id")).isFalse();
			review.validateState(next.providerState(), JSON.readValue(next.content(), Decision.class));
			var changed = new Decision(DecisionKind.CONTINUE, null, null, null, "A different local summary");
			assertThatExceptionOfType(AgentFailure.class).isThrownBy(() -> review.validateState(next.providerState(), changed));
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10) : Reply.json(nativeReply));
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> review.request(continued, new ProviderCall(() -> {})))
				.satisfies(failure -> {
					assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INVALID_RESPONSE);
					assertThat(failure.chargedMicros()).isEqualTo(60L);
				});
		}
	}

	@Test void modelRequestedWritesAreRejectedByTheExistingBusinessDecisionGate() throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			var reply = (ObjectNode) body(text("unused", 0L));
			reply.putArray("output").addObject().put("type", "function_call").put("call_id", "call_write")
				.put("name", "confirm_plan").put("arguments", "{}");
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10) : Reply.json(reply));
			var review = new OpenAiReview(stub.settings(), client, mock(OriginalInputs.class), mock(AssetService.class), JSON);
			var result = review.request(context(stub.settings()), new ProviderCall(() -> {}));
			assertThatExceptionOfType(AgentFailure.class).isThrownBy(() ->
				AgentRules.decision(JSON.readValue(result.content(), Decision.class), OpenAiSettings.REVIEW_VERSION, true))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(Problem.TOOL_NOT_ALLOWED));
			assertThat(result.units()).isEqualTo(60L);
		}
	}

	static ModelContext context(OpenAiSettings settings) {
		var now = Instant.parse("2026-12-04T00:00:00Z");
		var run = new Row(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), OpenAiSettings.REVIEW_VERSION,
			Scenario.SUCCESS, 0, 1, 1, 0, 0, 0, 0, 0, null, null, null, now, now, JSON.writeValueAsString(settings.reviewQuote(JSON)));
		var selected = new SourceRow(run.ownerId(), run.id(), UUID.randomUUID(), UUID.randomUUID(), 4, null, null, true);
		var input = new InputRequest("Synthetic protocol review", 0L, 0L, 1,
			List.of(new Selection(selected.assetId(), null, true)), false, false, now, now.plusSeconds(86400));
		return new ModelContext(run, input, List.of(selected), List.of("REQUIRED_EVIDENCE:" + selected.assetId()), List.of(), List.of());
	}
	static Action action(ModelContext context, Kind kind, int sequence, UUID parent, Integer index, String response, String state) {
		var run = context.run();
		return new Action(UUID.randomUUID(), run.ownerId(), run.id(), UUID.randomUUID(), context.sources().getFirst().inputId(),
			sequence, kind, kind == Kind.MODEL ? run.modelVersion() : "get_case_context", parent, index, UUID.randomUUID(), 1,
			UUID.randomUUID(), UUID.randomUUID(), ActionState.COMPLETED, "{}", response, "Synthetic action", null, 30000,
			5L, run.createdAt(), run.createdAt().plusMillis(5), state);
	}
}
