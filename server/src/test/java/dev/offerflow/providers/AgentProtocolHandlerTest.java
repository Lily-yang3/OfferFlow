package dev.offerflow.providers;

import java.util.*;
import org.junit.jupiter.api.Test;
import dev.offerflow.agents.*;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.assets.AssetService;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.*;
import static dev.offerflow.providers.OpenAiFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentProtocolHandlerTest {
	@Test void dmxStructuralRejectionsPersistOnlyFixedDiagnosticsAndKeepUnknownReservations() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var context = DmxApiReviewTest.context(stub.externalDmxSettings());
			var base = JSON.valueToTree(new Decision(DecisionKind.TOOLS,
				List.of(new ToolRequest("get_case_context", JSON.createObjectNode())), null, null, "SYNTHETIC_PRIVATE_VALUE"));
			var wrongBranch = base.deepCopy(); ((tools.jackson.databind.node.ObjectNode) wrongBranch).putArray("missing_information");
			var missing = base.deepCopy(); ((tools.jackson.databind.node.ObjectNode) missing).remove("summary");
			var wrongType = base.deepCopy(); ((tools.jackson.databind.node.ObjectNode) wrongType).putObject("summary")
				.put("SYNTHETIC_PRIVATE_FIELD", "SYNTHETIC_PRIVATE_VALUE");
			var unknown = base.deepCopy(); ((tools.jackson.databind.node.ObjectNode) unknown)
				.put("SYNTHETIC_PRIVATE_FIELD", "SYNTHETIC_PRIVATE_VALUE").put("cost", "SYNTHETIC_PRIVATE_VALUE");
			((tools.jackson.databind.node.ObjectNode) unknown).putArray("missing_information");
			var cases = Map.of(
				JSON.writeValueAsString(wrongBranch), "NULL_REQUIRED|$.missing_information|ARRAY",
				JSON.writeValueAsString(missing), "MISSING_FIELD|$.summary|MISSING",
				JSON.writeValueAsString(wrongType), "TYPE_MISMATCH|$.summary|OBJECT",
				JSON.writeValueAsString(unknown), "UNEXPECTED_FIELD|$|OBJECT",
				"{\"SYNTHETIC_PRIVATE_FIELD\":", "INVALID_JSON|$|UNAVAILABLE");
			for (var sample : cases.entrySet()) {
				var action = OpenAiReviewTest.action(context, Kind.MODEL, 1, null, null, null, null);
				var lease = new JobModels.Lease(new JobModels.Envelope(UUID.randomUUID(), UUID.randomUUID(), action.stepId(),
					action.inputId(), 1, 1, UUID.randomUUID()), action.workerId(), 1, AgentService.STEP, "{}", List.of());
				var agents = mock(AgentService.class);
				var usage = mock(UsageBudgetService.class);
				var reservation = mock(UsageModels.Reservation.class);
				var model = mock(AgentModel.class);
				when(agents.next(lease)).thenReturn(new AgentService.Next(null, null, null)).thenThrow(new AgentFailure(Problem.MODEL_LIMIT));
				when(agents.prepare(lease, null, null)).thenReturn(new Prepared(context.run(), null, null, action, reservation, context));
				when(model.request(eq(context), any(ProviderCall.class))).thenReturn(new ModelResponse(null, sample.getKey()));
				assertThatExceptionOfType(JobWorker.WorkFailure.class).isThrownBy(() ->
					new AgentHandler(agents, mock(AgentTools.class), model, usage, JSON).execute(lease));
				var summary = org.mockito.ArgumentCaptor.forClass(String.class);
				verify(agents).checkpoint(eq(lease), eq(action.id()), isNull(), summary.capture(), eq(Problem.INVALID_STRUCTURE), isNull());
				assertThat(summary.getValue()).contains(sample.getValue()).hasSizeLessThan(200)
					.doesNotContain("SYNTHETIC_PRIVATE_VALUE", "SYNTHETIC_PRIVATE_FIELD", "\"cost\"");
				verify(usage).unknown(reservation, ParsingModels.Problem.INVALID_RESPONSE);
				verify(usage, never()).settle(any(), anyLong(), any());
				verify(usage).release(lease);
				verify(model, times(1)).request(eq(context), any(ProviderCall.class));
			}
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void aRestoredLedgerStopsTheWorkerWithoutCallingTheModelOrReservingAnotherAction() {
		var agents = mock(AgentService.class);
		var model = mock(AgentModel.class);
		var tools = mock(AgentTools.class);
		var usage = mock(UsageBudgetService.class);
		var lease = mock(JobModels.Lease.class);
		doThrow(new AppException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
			UsageBudgetService.RECONCILIATION_REQUIRED, "Synthetic restored ledger gate")).when(agents).start(lease);
		assertThatExceptionOfType(JobWorker.WorkFailure.class).isThrownBy(() ->
			new AgentHandler(agents, tools, model, usage, JSON).execute(lease));
		verify(agents).failure(lease, Problem.PROVIDER_DISABLED);
		verify(agents, never()).prepare(any(), any(), any());
		verifyNoInteractions(model, tools);
		verify(usage).release(lease);
		verifyNoMoreInteractions(usage);
	}

	@Test void sourceFenceFailureDuringTheFreeCountSettlesZeroAndNeverSendsGeneration() throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			var context = OpenAiReviewTest.context(stub.settings());
			var action = OpenAiReviewTest.action(context, Kind.MODEL, 1, null, null, null, null);
			var lease = new JobModels.Lease(new JobModels.Envelope(UUID.randomUUID(), UUID.randomUUID(), action.stepId(),
				action.inputId(), 1, 1, UUID.randomUUID()), action.workerId(), 1, AgentService.STEP, "{}", List.of());
			var agents = mock(AgentService.class);
			var usage = mock(UsageBudgetService.class);
			var reservation = mock(UsageModels.Reservation.class);
			when(agents.next(lease)).thenReturn(new AgentService.Next(null, null, null));
			when(agents.prepare(lease, null, null)).thenReturn(new Prepared(context.run(), null, null, action, reservation, context));
			when(agents.failure(any(), any())).thenReturn(true);
			doAnswer(call -> {
				if (stub.count("/responses/input_tokens") > 0) throw new AgentFailure(Problem.SOURCE_OUTDATED);
				return null;
			}).when(agents).fence(lease);
			stub.respond(request -> {
				assertThat(request.path()).isEqualTo("/v1/responses/input_tokens");
				return count(10).delayed(400);
			});
			var protocol = new OpenAiReview(stub.settings(), client, mock(OriginalInputs.class), mock(AssetService.class), JSON);
			var model = new AgentModel() {
				@Override public ModelResponse request(ModelContext value) { throw new AssertionError("Protocol must not fall back to demo"); }
				@Override public ModelResponse request(ModelContext value, ProviderCall call) { return protocol.request(value, call); }
			};
			assertThatExceptionOfType(JobWorker.WorkFailure.class).isThrownBy(() ->
				new AgentHandler(agents, mock(AgentTools.class), model, usage, JSON).execute(lease));
			assertThat(stub.count("/responses/input_tokens")).isEqualTo(1);
			assertThat(stub.count("/responses")).isZero();
			verify(usage).settle(reservation, 0, ParsingModels.Problem.TIMEOUT_UNKNOWN);
			verify(usage, never()).unknown(any(), any());
			verify(usage).release(lease);
			verify(agents).checkpoint(eq(lease), eq(action.id()), isNull(), contains("before a billable request"), eq(Problem.SOURCE_OUTDATED));
		}
	}
}
