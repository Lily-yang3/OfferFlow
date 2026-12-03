package dev.offerflow.parsing;

import java.time.Instant;
import java.util.List;
import java.util.Map;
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

	@Test void workerInvokesProviderOnlyOnceForEachClaimedAttempt() {
		for (var scenario : List.of(Scenario.RATE_LIMIT_ONCE, Scenario.TIMEOUT_UNKNOWN, Scenario.INVALID_RESPONSE)) {
			var provider = spy(new DemoProvider());
			var jobs = mock(JobService.class);
			var handler = new ParsingHandler(parses, usage, provider, json);
			var worker = new JobWorker(jobs, Map.of(ParsingService.STEP, handler), lease.workerId(), json);
			var attempts = scenario == Scenario.RATE_LIMIT_ONCE ? 2 : scenario == Scenario.TIMEOUT_UNKNOWN ? 3 : 1;
			for (int attempt = 1; attempt <= attempts; attempt++) {
				var event = new JobModels.Envelope(UUID.randomUUID(), jobId, lease.event().stepId(),
					lease.event().inputSnapshotId(), 1, attempt, lease.event().requestId());
				var current = new JobModels.Lease(event, lease.workerId(), attempt, ParsingService.STEP, "{}", List.of());
				var prepared = prepared(scenario, current);
				when(parses.prepare(current)).thenReturn(prepared);
				when(jobs.claim(event, current.workerId())).thenReturn(new JobModels.Claim(JobModels.ClaimStatus.ACQUIRED, current));
				when(jobs.fail(eq(current), any())).thenReturn(JobModels.FinishStatus.COMMITTED);
				when(jobs.complete(eq(current), anyString())).thenReturn(JobModels.FinishStatus.COMMITTED);
				var receipt = worker.process(event);
				var failure = scenario == Scenario.INVALID_RESPONSE ? JobModels.Failure.INVALID_RESULT
					: scenario == Scenario.RATE_LIMIT_ONCE && attempt == 2 ? null : JobModels.Failure.TRANSIENT_FAILURE;
				assertThat(receipt).isEqualTo(new JobWorker.Receipt(JobModels.ClaimStatus.ACQUIRED, JobModels.FinishStatus.COMMITTED, failure));
				verify(provider).parse(prepared.source().media(), scenario, attempt);
				verify(parses).prepare(current);
				verify(usage).release(current);
				if (failure == null) {
					verify(jobs).complete(eq(current), anyString());
					verify(jobs, never()).fail(eq(current), any());
				} else {
					verify(jobs).fail(current, failure);
					verify(jobs, never()).complete(eq(current), anyString());
				}
			}
			verify(provider, times(attempts)).parse(any(), any(), anyInt());
			verify(jobs, times(attempts)).claim(any(), any());
		}
	}

	private ParsingHandler handler(Scenario scenario) {
		var provider = new DemoProvider();
		when(parses.prepare(lease)).thenReturn(prepared(scenario, lease));
		return new ParsingHandler(parses, usage, provider, json);
	}

	private Prepared prepared(Scenario scenario, JobModels.Lease current) {
		var media = new AssetModels.Media(AssetModels.Format.PDF, "a".repeat(64), 100, null, null, null, 1);
		var quote = new DemoProvider().quote(media);
		var row = new Row(parseId, owner, assetId, parseId, null, jobId, 4, media.sha256(), "{}", scenario, DemoProvider.VERSION, "{}", null, Instant.now());
		var receipt = current.equals(lease) ? reservation : new UsageModels.Reservation(UUID.randomUUID(), owner, parseId,
			jobId, current.event().stepId(), current.generation(), current.workerId(), current.event().attempt(),
			"global", "owner", "root", quote.currency(), quote.priceVersion(), quote.unitPriceMicros(), quote.maximumUnits(),
			1_000_000, UsageModels.State.RESERVED, null, null, null, Instant.now(), null);
		return new Prepared(new Source(row, media, quote), receipt, current.event().attempt());
	}
}
