package dev.offerflow.parsing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.*;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.parsing.UsageModels.*;
import dev.offerflow.providers.*;
import dev.offerflow.recovery.RecoveryJournal;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ParsingAdmissionTest {
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
	private static final Quote QUOTE = new Quote("DEMO_CREDIT", "demo-units-v1", 1_000_000L, 1);

	@Test void recoveryAccountingStopsTheProtocolWorkerBeforeReservationOrOriginalProcessing() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var fixture = new Fixture(stub.settings().reviewQuote(OpenAiFixture.JSON), true);
			when(fixture.recovery.usageReconciliationRequired()).thenReturn(true);
			fixture.assertRejected(Problem.PROVIDER_DISABLED);
			verify(fixture.provider, never()).parse(any(Source.class), anyInt(), any(ProviderCall.class));
			verify(fixture.ledger, never()).insertSlot(any(), any(), any());
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void overBudgetPreparationRejectsBeforeProviderAndCreatesNoUsage() {
		for (int scope = 0; scope < 3; scope++) {
			var fixture = new Fixture(QUOTE);
			var budget = fixture.budgets.get(scope);
			when(fixture.ledger.lockBudget(budget.budgetKey())).thenReturn(new Budget(budget.budgetKey(),
				budget.ownerId(), budget.limitMicros(), 1_000_000, budget.limitMicros() - 1_000_001, budget.callLimit(), 1));
			fixture.assertRejected(Problem.BUDGET_EXCEEDED);
			verify(fixture.ledger).lockBudget(budget.budgetKey());
		}
	}

	@Test void unknownPricingPreparationRejectsBeforeProviderAndCreatesNoUsage() {
		for (var quote : new Quote[]{null, new Quote("DEMO_CREDIT", "demo-units-v1", null, 1),
				new Quote("CNY", "demo-units-v1", 1_000_000L, 1),
				new Quote("DEMO_CREDIT", "unknown-units", 1_000_000L, 1),
				new Quote("DEMO_CREDIT", "demo-units-v1", 0L, 1)}) {
			var fixture = new Fixture(quote);
			fixture.assertRejected(Problem.PRICE_UNKNOWN);
			verify(fixture.provider, never()).quote(any());
		}
		var changedQuote = new Fixture(QUOTE);
		when(changedQuote.provider.quote(changedQuote.media)).thenReturn(new Quote("DEMO_CREDIT", "demo-units-v1", 1_000_000L, 2));
		changedQuote.assertRejected(Problem.PRICE_UNKNOWN);
		verify(changedQuote.provider).quote(changedQuote.media);
	}

	@Test void exactBudgetPreparationReservesBeforeInvokingProvider() {
		var fixture = new Fixture(QUOTE);
		var request = fixture.budgets.getLast();
		when(fixture.ledger.lockBudget(request.budgetKey())).thenReturn(new Budget(request.budgetKey(), fixture.owner,
			request.limitMicros(), 1_000_000, request.limitMicros() - 2_000_000, request.callLimit(), 1));
		var receipt = new java.util.concurrent.atomic.AtomicReference<Reservation>();
		doAnswer(invocation -> { receipt.set(invocation.getArgument(0)); return null; }).when(fixture.ledger).insert(any());
		when(fixture.ledger.hold(anyString(), eq(1_000_000L))).thenReturn(1);
		when(fixture.ledger.row(eq(fixture.owner), any())).thenAnswer(invocation -> receipt.get());
		when(fixture.ledger.lock(eq(fixture.owner), any())).thenAnswer(invocation -> receipt.get());
		when(fixture.ledger.settleBudget(anyString(), eq(1_000_000L), eq(1_000_000L))).thenReturn(1);
		when(fixture.ledger.settle(any(), eq(1L), eq(1_000_000L), isNull(), eq(NOW))).thenReturn(1);
		when(fixture.provider.parse(fixture.media, Scenario.SUCCESS, 1))
			.thenReturn(new DemoProvider().parse(fixture.media, Scenario.SUCCESS, 1));
		var result = fixture.json.readValue(fixture.handler.execute(fixture.lease), Result.class);
		assertThat(result.reservationId()).isEqualTo(receipt.get().id());
		assertThat(result.simulated()).isTrue();
		assertThat(receipt.get().reservedMicros()).isEqualTo(1_000_000);
		var order = inOrder(fixture.ledger, fixture.provider);
		order.verify(fixture.ledger).insert(receipt.get());
		for (var budget : fixture.budgets) order.verify(fixture.ledger).hold(budget.budgetKey(), 1_000_000);
		order.verify(fixture.provider).parse(fixture.media, Scenario.SUCCESS, 1);
		order.verify(fixture.ledger).settle(receipt.get(), 1, 1_000_000, null, NOW);
		order.verify(fixture.ledger).releaseSlot(fixture.lease);
	}

	private static final class Fixture {
		final UUID owner = UUID.randomUUID(), parse = UUID.randomUUID(), asset = UUID.randomUUID(), job = UUID.randomUUID();
		final JsonMapper json = new JsonMapper();
		final UsageMapper ledger = mock(UsageMapper.class);
		final ParsingMapper parses = mock(ParsingMapper.class);
		final JobMapper jobMapper = mock(JobMapper.class);
		final JobService jobs = mock(JobService.class);
		final ProviderAdapter provider = mock(ProviderAdapter.class);
		final RecoveryJournal recovery = mock(RecoveryJournal.class);
		final AssetModels.Media media = new AssetModels.Media(AssetModels.Format.PDF, "a".repeat(64), 100, null, null, null, 1);
		final JobModels.Envelope event = new JobModels.Envelope(UUID.randomUUID(), job, UUID.randomUUID(), UUID.randomUUID(), 1, 1, UUID.randomUUID());
		final JobModels.Lease lease = new JobModels.Lease(event, UUID.randomUUID(), 1, ParsingService.STEP, "not-used", List.of());
		final List<Budget> budgets = List.of(
			new Budget("demo:global:2026-01-01", null, UsageBudgetRules.GLOBAL_LIMIT, 0, 0, 2000, 0),
			new Budget("demo:owner:" + owner + ":2026-01-01", owner, UsageBudgetRules.OWNER_LIMIT, 0, 0, 200, 0),
			new Budget("demo:request:" + parse, owner, UsageBudgetRules.REQUEST_LIMIT, 0, 0, 6, 0));
		final ParsingHandler handler;

		Fixture(Quote quote) { this(quote, false); }

		Fixture(Quote quote, boolean protocol) {
			var version = protocol ? OpenAiSettings.PARSE_VERSION : DemoProvider.VERSION;
			var assets = mock(AssetService.class);
			var assetMapper = mock(AssetMapper.class);
			var original = mock(AssetModels.Row.class);
			when(original.version()).thenReturn(4L);
			when(original.sha256()).thenReturn(media.sha256());
			when(assetMapper.lock(owner, asset)).thenReturn(original);
			var view = mock(AssetModels.View.class);
			when(view.state()).thenReturn(AssetModels.State.READY);
			when(view.media()).thenReturn(media);
			when(assets.get(owner, asset)).thenReturn(view);
			var row = new Row(parse, owner, asset, parse, null, job, 4, media.sha256(), json.writeValueAsString(media),
				Scenario.SUCCESS, version, json.writeValueAsString(quote), null, NOW);
			when(parses.byJob(owner, job)).thenReturn(row);
			when(parses.problem(eq(owner), eq(parse), nullable(Problem.class))).thenReturn(1);
			var jobRow = new JobModels.JobRow(job, owner, ParsingService.STEP, version, event.inputSnapshotId(),
				1, "reviewed-unit-input", JobModels.JobState.RUNNING, 1, event.requestId(), NOW, NOW);
			var input = new JobModels.InputSnapshot(event.inputSnapshotId(), owner, 1,
				json.writeValueAsString(new Input(parse, asset, parse, media.sha256(), Scenario.SUCCESS)), true);
			when(jobMapper.workerJob(job)).thenReturn(jobRow);
			when(jobMapper.input(owner, event.inputSnapshotId())).thenReturn(input);
			when(jobMapper.envelope(event.eventId())).thenReturn(event);
			when(jobMapper.steps(owner, job)).thenReturn(List.of(new JobModels.Step(event.stepId(), owner, job, 0,
				ParsingService.STEP, JobModels.StepState.RUNNING, 1, 3, 1, lease.workerId(), NOW.plusSeconds(30),
				null, null, null, null, NOW)));
			when(jobMapper.now()).thenReturn(NOW);
			when(jobs.renew(lease)).thenReturn(true);
			when(ledger.lockScope("global")).thenReturn(UsageBudgetService.GLOBAL_SLOTS);
			when(ledger.lockScope("owner:" + owner)).thenReturn(UsageBudgetService.OWNER_SLOTS);
			when(ledger.slot(owner, lease)).thenReturn(1);
			for (var budget : budgets) when(ledger.lockBudget(budget.budgetKey())).thenReturn(budget);
			when(provider.quote(media)).thenReturn(QUOTE);
			when(provider.quote(media, version)).thenReturn(quote);
			var protocolSettings = mock(OpenAiSettings.class);
			when(protocolSettings.enabled()).thenReturn(protocol);
			var usage = new UsageBudgetService(ledger, jobMapper, mock(LocalUsageProcess.class), recovery);
			var service = new ParsingService(parses, assetMapper, assets, jobMapper, jobs, ledger, usage,
				mock(IdempotencyMapper.class), new ParsingSettings(true), provider, json, protocolSettings,
				mock(dev.offerflow.providers.DmxApiSettings.class), mock(LocalAsrProvider.class));
			handler = new ParsingHandler(service, usage, provider, json);
		}

		void assertRejected(Problem problem) {
			assertThatExceptionOfType(JobWorker.WorkFailure.class).isThrownBy(() -> handler.execute(lease))
				.withMessage("PERMANENT_FAILURE");
			verify(parses).problem(owner, parse, problem);
			verify(parses, never()).problem(eq(owner), eq(parse), isNull());
			verify(provider, never()).parse(any(), any(), anyInt());
			verify(ledger, never()).insert(any());
			verify(ledger, never()).hold(anyString(), anyLong());
			verify(ledger, never()).settleBudget(anyString(), anyLong(), anyLong());
			verify(ledger, never()).settle(any(), anyLong(), anyLong(), any(), any());
			verify(ledger, never()).unknown(any(), any());
			verify(ledger).releaseSlot(lease);
		}
	}
}
