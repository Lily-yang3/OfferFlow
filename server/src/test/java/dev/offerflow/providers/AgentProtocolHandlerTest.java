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
