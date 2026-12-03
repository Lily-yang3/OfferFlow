package dev.offerflow.parsing;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.parsing.UsageModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UsageBudgetServiceTest {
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
		var service = new UsageBudgetService(mapper, mock(JobMapper.class), mock(LocalUsageProcess.class));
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
