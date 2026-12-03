package dev.offerflow.parsing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.ParsingModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ParsingHandlerTest {
	private final ParsingService parses = mock(ParsingService.class);
	private final UsageBudgetService usage = mock(UsageBudgetService.class);
	private final JsonMapper json = new JsonMapper();
	private final UUID parseId = UUID.randomUUID(), assetId = UUID.randomUUID(), jobId = UUID.randomUUID(), owner = UUID.randomUUID();
	private final JobModels.Lease lease = new JobModels.Lease(new JobModels.Envelope(UUID.randomUUID(), jobId, UUID.randomUUID(),
		UUID.randomUUID(), 1, 1, UUID.randomUUID()), UUID.randomUUID(), 1, ParsingService.STEP, "ignored-untrusted-lease-body", List.of());
	private UsageModels.Reservation reservation;

	@BeforeEach void fixture() {
		reservation = new UsageModels.Reservation(UUID.randomUUID(), owner, parseId, jobId, lease.event().stepId(), 1,
			lease.workerId(), 1, "global", "owner", "root", "DEMO_CREDIT", "demo-units-v1",
			1_000_000, 1, 1_000_000, UsageModels.State.RESERVED, null, null, null, Instant.now(), null);
		when(parses.failure(any(), any())).thenReturn(true);
	}

	@Test void resultIsAProposalBoundToTheDurableRunAndSettledInvocation() {
		var handler = handler(Scenario.SUCCESS);
		var result = json.readValue(handler.execute(lease), Result.class);
		assertThat(result.parseId()).isEqualTo(parseId);
		assertThat(result.assetId()).isEqualTo(assetId);
		assertThat(result.simulated()).isTrue();
		assertThat(result.reservationId()).isEqualTo(reservation.id());
		verify(usage).settle(reservation, 1, null);
		verify(parses, never()).failure(any(), any());
	}

	@Test void rateLimitHasKnownZeroUsageWhileTimeoutRetainsUnknownUsage() {
		assertThatExceptionOfType(JobWorker.WorkFailure.class).isThrownBy(() -> handler(Scenario.RATE_LIMIT_ONCE).execute(lease))
			.withMessage("TRANSIENT_FAILURE");
		verify(usage).settle(reservation, 0, Problem.RATE_LIMITED);
		clearInvocations(usage);
		assertThatExceptionOfType(JobWorker.WorkFailure.class).isThrownBy(() -> handler(Scenario.TIMEOUT_UNKNOWN).execute(lease))
			.withMessage("TRANSIENT_FAILURE");
		verify(usage).unknown(reservation, Problem.TIMEOUT_UNKNOWN);
		verify(usage, never()).settle(any(), anyLong(), any());
	}

	@Test void knownUsageFromAnInvalidBodyIsSettledButNoSuccessfulResultIsReturned() {
		assertThatExceptionOfType(JobWorker.WorkFailure.class).isThrownBy(() -> handler(Scenario.INVALID_RESPONSE).execute(lease))
			.withMessage("INVALID_RESULT");
		verify(usage).settle(reservation, 1, Problem.INVALID_RESPONSE);
		verify(parses).failure(lease, Problem.INVALID_RESPONSE);
	}

	@Test void unclassifiedExecutionFailureDoesNotInventAReceiptOrDemoSuccess() {
		handler(Scenario.SUCCESS);
		var broken = mock(ProviderAdapter.class);
		when(broken.parse(any(), any(), anyInt())).thenThrow(new IllegalStateException("synthetic process failure"));
		assertThatExceptionOfType(IllegalStateException.class).isThrownBy(() ->
			new ParsingHandler(parses, usage, broken, json).execute(lease)).withMessage("synthetic process failure");
		verify(usage).release(lease);
		verifyNoMoreInteractions(usage);
		verify(parses, never()).failure(any(), any());
	}

	private ParsingHandler handler(Scenario scenario) {
		var provider = new DemoProvider();
		var media = new AssetModels.Media(AssetModels.Format.PDF, "a".repeat(64), 100, null, null, null, 1);
		var quote = provider.quote(media);
		var row = new Row(parseId, owner, assetId, parseId, null, jobId, 4, media.sha256(), "{}", scenario, DemoProvider.VERSION, "{}", null, Instant.now());
		when(parses.prepare(lease)).thenReturn(new Prepared(new Source(row, media, quote), reservation, 1));
		return new ParsingHandler(parses, usage, provider, json);
	}
}
