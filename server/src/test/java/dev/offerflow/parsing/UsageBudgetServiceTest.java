package dev.offerflow.parsing;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.jobs.JobModels;
import dev.offerflow.parsing.UsageModels.*;
import dev.offerflow.providers.*;
import dev.offerflow.recovery.RecoveryJournal;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UsageBudgetServiceTest {
	@Test void localNoFeeContractStillHasDurableCallLimitsAndCannotBecomeADemoOrPaidQuote() {
		var quote = new LocalAsrSettings(false, null, "a".repeat(64)).quote(OpenAiFixture.JSON);
		assertThat(UsageBudgetRules.reserve(quote)).isZero();
		assertThat(quote.simulated()).isFalse();
		assertThatCode(() -> UsageBudgetRules.admit(new Budget("native", UUID.randomUUID(), 0, 0, 0, 6, 5), 0)).doesNotThrowAnyException();
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() ->
			UsageBudgetRules.admit(new Budget("native", UUID.randomUUID(), 0, 0, 0, 6, 6), 0));
		for (var invalid : new Quote[]{
			new Quote("CNY", quote.priceVersion(), 0L, 1, quote.limits(), quote.policyJson(), quote.scope()),
			new Quote("DEMO_CREDIT", quote.priceVersion(), 0L, 1, quote.limits(), quote.policyJson(), quote.scope()),
			new Quote(quote.currency(), quote.priceVersion(), 1L, 1, quote.limits(), quote.policyJson(), quote.scope()),
			new Quote(quote.currency(), quote.priceVersion(), 0L, 1, new Limits(1, 1, 1), quote.policyJson(), quote.scope()),
			new Quote(quote.currency(), quote.priceVersion(), 0L, 1, quote.limits(), quote.policyJson(), "demo")}) {
			assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.reserve(invalid));
		}
		var mapper = mock(UsageMapper.class);
		var service = new UsageBudgetService(mapper, mock(JobMapper.class), mock(LocalUsageProcess.class), mock(RecoveryJournal.class));
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() ->
			service.reserveAgent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, quote, mock(JobModels.Lease.class)));
		verifyNoInteractions(mapper);
	}

	@Test void anUncertainNativeExecutionDoesNotInventUnknownSupplierChargesOrDoubleSettle() {
		var quote = new LocalAsrSettings(false, null, "a".repeat(64)).quote(OpenAiFixture.JSON);
		var now = Instant.parse("2026-12-10T12:00:00Z");
		var receipt = new Reservation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
			1, UUID.randomUUID(), 1, "native-global", "native-owner", "native-request", quote.currency(), quote.priceVersion(),
			0, 1, 0, State.RESERVED, null, null, null, now, null);
		var settled = new Reservation(receipt.id(), receipt.ownerId(), receipt.parseId(), receipt.jobId(), receipt.stepId(),
			receipt.generation(), receipt.workerId(), receipt.attempt(), receipt.globalKey(), receipt.ownerKey(), receipt.requestKey(),
			receipt.currency(), receipt.priceVersion(), 0, 1, 0, State.SETTLED, 0L, 0L, ParsingModels.Problem.TIMEOUT_UNKNOWN, now, now);
		var mapper = mock(UsageMapper.class);
		var jobs = mock(JobMapper.class);
		when(jobs.now()).thenReturn(now);
		when(mapper.row(receipt.ownerId(), receipt.id())).thenReturn(receipt, settled);
		when(mapper.lock(receipt.ownerId(), receipt.id())).thenReturn(receipt, settled);
		for (var key : new String[]{receipt.globalKey(), receipt.ownerKey(), receipt.requestKey()}) {
			when(mapper.lockBudget(key)).thenReturn(new Budget(key, receipt.ownerId(), 0, 0, 0, 6, 1));
		}
		when(mapper.settle(receipt, 0, 0, ParsingModels.Problem.TIMEOUT_UNKNOWN, now)).thenReturn(1);
		var service = new UsageBudgetService(mapper, jobs, mock(LocalUsageProcess.class), mock(RecoveryJournal.class));
		service.unknown(receipt, ParsingModels.Problem.TIMEOUT_UNKNOWN);
		service.unknown(receipt, ParsingModels.Problem.TIMEOUT_UNKNOWN);
		verify(mapper, times(1)).settle(receipt, 0, 0, ParsingModels.Problem.TIMEOUT_UNKNOWN, now);
		verify(mapper, never()).unknown(any(), any());
		verify(mapper, never()).settleBudget(anyString(), anyLong(), anyLong());
	}

	@Test void cnyQuotesHaveAnIndependentStableNamespaceButCannotEscapeRestoredAccounting() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var settings = stub.dmxSettings();
			var quote = settings.reviewQuote(OpenAiFixture.JSON);
			assertThat(UsageBudgetRules.reserve(quote)).isEqualTo(67584);
			assertThat(quote.scope()).isEqualTo("dmxapi-loopback");
			var crossed = new Quote("CNY", stub.settings().reviewQuote(OpenAiFixture.JSON).priceVersion(), 1L,
				quote.maximumUnits(), quote.limits(), quote.policyJson(), quote.scope());
			assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.reserve(crossed));
			var mapper = mock(UsageMapper.class);
			var clock = mock(JobMapper.class);
			var process = mock(LocalUsageProcess.class);
			var recovery = mock(RecoveryJournal.class);
			when(recovery.usageReconciliationRequired()).thenReturn(true);
			for (var date : new String[]{"2026-12-04T23:59:59Z", "2026-12-05T00:00:01Z"}) {
				when(clock.now()).thenReturn(Instant.parse(date));
				var restarted = new UsageBudgetService(mapper, clock, process, recovery);
				assertThatExceptionOfType(AppException.class).isThrownBy(() ->
					restarted.reserve(mock(ParsingModels.Row.class), quote, mock(JobModels.Lease.class)))
					.satisfies(failure -> assertThat(failure.code()).isEqualTo(UsageBudgetService.RECONCILIATION_REQUIRED));
				assertThatExceptionOfType(AppException.class).isThrownBy(() ->
					restarted.reserveAgent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, quote, mock(JobModels.Lease.class)))
					.satisfies(failure -> assertThat(failure.status().value()).isEqualTo(503));
			}
			verifyNoInteractions(mapper, clock, process);
			assertThat(stub.requests()).isEmpty();
		}
	}

	@ParameterizedTest @EnumSource(value = OpenAiSettings.Mode.class, names = {"LOOPBACK", "EXTERNAL"})
	void restoredAccountingDeniesBothReservationsBeforeAnyDailyBudgetOrSlotIsTouched(OpenAiSettings.Mode mode) throws Exception {
		try (var stub = new OpenAiFixture()) {
			var settings = (tools.jackson.databind.node.ObjectNode) OpenAiFixture.JSON.valueToTree(stub.settings());
			settings.put("mode", mode.name()).put("api_key", "synthetic-rotated-key");
			if (mode == OpenAiSettings.Mode.EXTERNAL) settings.put("endpoint", "https://api.openai.com/v1")
				.put("external_calls_approved", true).put("approval_reference", "SYNTHETIC_OFFLINE_POLICY_ONLY")
				.put("data_region", "SYNTHETIC_NO_REGION_GUARANTEE");
			var configured = OpenAiFixture.JSON.treeToValue(settings, OpenAiSettings.class);
			configured.validate();
			var quote = configured.reviewQuote(OpenAiFixture.JSON);
			var mapper = mock(UsageMapper.class);
			var jobs = mock(JobMapper.class);
			var process = mock(LocalUsageProcess.class);
			var recovery = mock(RecoveryJournal.class);
			when(recovery.usageReconciliationRequired()).thenReturn(true);
			var service = new UsageBudgetService(mapper, jobs, process, recovery);
			for (var date : new String[]{"2026-12-04T23:59:59Z", "2026-12-05T00:00:01Z"}) {
				when(jobs.now()).thenReturn(Instant.parse(date));
				var lease = mock(JobModels.Lease.class);
				var parse = mock(ParsingModels.Row.class);
				assertThatExceptionOfType(AppException.class).isThrownBy(() -> service.reserve(parse, quote, lease))
					.satisfies(failure -> assertThat(failure.code()).isEqualTo(UsageBudgetService.RECONCILIATION_REQUIRED));
				assertThatExceptionOfType(AppException.class).isThrownBy(() ->
					service.reserveAgent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, quote, lease))
					.satisfies(failure -> assertThat(failure.status().value()).isEqualTo(503));
			}
			verifyNoInteractions(mapper, jobs, process);
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void reconciliationDoesNotRewriteOrPreventSettlementOfAnExistingUsdReceipt() throws Exception {
		try (var stub = new OpenAiFixture()) {
			var quote = stub.settings().reviewQuote(OpenAiFixture.JSON);
			var row = new Reservation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				1, UUID.randomUUID(), 1, "global", "owner", "request", quote.currency(), quote.priceVersion(),
				1, quote.maximumUnits(), quote.maximumUnits(), State.UNKNOWN, null, null, ParsingModels.Problem.TIMEOUT_UNKNOWN,
				Instant.parse("2026-12-04T23:59:59Z"), null);
			var mapper = mock(UsageMapper.class);
			var jobs = mock(JobMapper.class);
			var recovery = mock(RecoveryJournal.class);
			when(recovery.usageReconciliationRequired()).thenReturn(true);
			when(mapper.row(row.ownerId(), row.id())).thenReturn(row);
			when(mapper.lock(row.ownerId(), row.id())).thenReturn(row);
			for (var key : new String[]{row.globalKey(), row.ownerKey(), row.requestKey()}) {
				when(mapper.lockBudget(key)).thenReturn(new Budget(key, row.ownerId(), 1_000_000, row.reservedMicros(), 0, 6, 1));
				when(mapper.settleBudget(key, row.reservedMicros(), 51)).thenReturn(1);
			}
			var now = Instant.parse("2026-12-05T00:00:01Z");
			when(jobs.now()).thenReturn(now);
			when(mapper.settle(row, 51, 51, null, now)).thenReturn(1);
			var service = new UsageBudgetService(mapper, jobs, mock(LocalUsageProcess.class), recovery);
			service.settle(row, 51, null);
			verify(mapper).settle(row, 51, 51, null, now);
			verifyNoInteractions(recovery);
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void usdBoundsAreDistinctFromDemoAndUnknownAmountsStillConsumeTheWholeReservation() throws Exception {
		try (var stub = new dev.offerflow.providers.OpenAiFixture()) {
			var quote = stub.settings().reviewQuote(dev.offerflow.providers.OpenAiFixture.JSON);
			var amount = UsageBudgetRules.reserve(quote);
			assertThat(amount).isEqualTo(49152);
			var full = new Budget("openai-loopback:request:synthetic", UUID.randomUUID(), amount, amount, 0, 8, 1);
			assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.admit(full, 1));
			var wrongScope = new Quote(quote.currency(), quote.priceVersion(), quote.unitPriceMicros(), amount,
				quote.limits(), quote.policyJson(), "demo");
			assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.reserve(wrongScope));
			assertThat(stub.requests()).isEmpty();
		}
	}

	@Test void unknownPriceCurrencyOrQuoteCannotBeTreatedAsFree() {
		for (var quote : new Quote[]{
			null, new Quote("DEMO_CREDIT", "demo-units-v1", null, 1),
			new Quote("CNY", "demo-units-v1", 1_000_000L, 1),
			new Quote("DEMO_CREDIT", "unapproved-price", 1_000_000L, 1),
			new Quote("DEMO_CREDIT", "demo-units-v1", 0L, 1)}) {
			assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.reserve(quote))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ParsingModels.Problem.PRICE_UNKNOWN));
		}
	}

	@Test void exactBudgetAdmissionIncludesHeldUnknownAmountsAndTheIndependentCallLimit() {
		var owner = UUID.randomUUID();
		var exact = new Budget("demo", owner, 10_000_000, 4_000_000, 5_000_000, 6, 5);
		assertThatCode(() -> UsageBudgetRules.admit(exact, 1_000_000)).doesNotThrowAnyException();
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.admit(exact, 1_000_001));
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.admit(
			new Budget("demo", owner, 10_000_000, 0, 0, 6, 6), 0));
		assertThat(UsageBudgetRules.reserve(new Quote("DEMO_CREDIT", "demo-units-v1", 1_000_000L, 100))).isEqualTo(100_000_000);
	}

	@Test void overreportedUsageIsNotClampedToTheReservationOrSilentlyMadeFree() {
		var row = reservation(State.RESERVED, null, null);
		assertThat(UsageBudgetRules.settle(row, 2)).isEqualTo(2_000_000);
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.settle(row, 3));
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> UsageBudgetRules.settle(row, -1));
	}

	@Test void repeatedSettlementIsIdempotentButConflictingReceiptsAreRefused() {
		var mapper = mock(UsageMapper.class);
		var row = reservation(State.SETTLED, 1L, 1_000_000L);
		when(mapper.row(row.ownerId(), row.id())).thenReturn(row);
		when(mapper.lock(row.ownerId(), row.id())).thenReturn(row);
		for (var key : new String[]{row.globalKey(), row.ownerKey(), row.requestKey()}) {
			when(mapper.lockBudget(key)).thenReturn(new Budget(key, row.ownerId(), 600_000_000, 0, 1_000_000, 6, 1));
		}
		var service = new UsageBudgetService(mapper, mock(JobMapper.class), mock(LocalUsageProcess.class), mock(RecoveryJournal.class));
		service.settle(row, 1, null);
		verify(mapper, never()).settleBudget(anyString(), anyLong(), anyLong());
		assertThatExceptionOfType(IllegalStateException.class).isThrownBy(() -> service.settle(row, 2, null))
			.withMessage("Conflicting usage settlement");
		assertThatExceptionOfType(IllegalStateException.class).isThrownBy(() -> service.unknown(row, ParsingModels.Problem.TIMEOUT_UNKNOWN));
	}

	private static Reservation reservation(State state, Long units, Long amount) {
		return new Reservation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
			1, UUID.randomUUID(), 1, "global", "owner", "request", "DEMO_CREDIT", "demo-units-v1",
			1_000_000, 2, 2_000_000, state, units, amount, null, Instant.parse("2026-01-01T00:00:00Z"),
			state == State.SETTLED ? Instant.parse("2026-01-01T00:00:01Z") : null);
	}
}
