package dev.offerflow.jobs;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobModels.*;
import dev.offerflow.jobs.OutboxDispatcher.*;
import static org.assertj.core.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JobsCoreIT {
	ConfigurableApplicationContext context;
	JobService jobs;
	OutboxService outbox;
	JobMapper mapper;
	JdbcTemplate db;
	JsonMapper json;
	TransactionTemplate transaction;
	UUID owner;

	@BeforeAll
	void start() {
		context = WorkerProcessProbe.context();
		jobs = context.getBean(JobService.class);
		outbox = context.getBean(OutboxService.class);
		mapper = context.getBean(JobMapper.class);
		db = context.getBean(JdbcTemplate.class);
		json = context.getBean(JsonMapper.class);
		transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
	}

	@AfterAll void close() { if (context != null) context.close(); }
	@BeforeEach void owner() { owner = user(); }

	@Test
	void creationOutboxAndIdempotencyRollBackTogetherAndRetryKeepsOneIdentity() {
		var key = UUID.randomUUID();
		var spec = spec(2, "probe");
		transaction.executeWithoutResult(status -> {
			var job = jobs.submit(owner, key, spec);
			assertThat(job.dispatches()).hasSize(1);
			assertThat(count("processing_jobs")).isEqualTo(1);
			assertThat(count("idempotency_records")).isEqualTo(1);
			status.setRollbackOnly();
		});
		for (var table : List.of("job_input_snapshots", "processing_jobs", "job_steps", "outbox_events", "idempotency_records")) {
			assertThat(count(table)).isZero();
		}
		var first = jobs.submit(owner, key, spec);
		assertThat(jobs.submit(owner, key, spec).id()).isEqualTo(first.id());
		assertThat(jobs.submit(owner, UUID.randomUUID(), spec).id()).isEqualTo(first.id());
		assertThatThrownBy(() -> jobs.submit(owner, key, new Spec("changed", "v1", spec.input(), List.of("probe"), 2)))
			.isInstanceOf(AppException.class).extracting(error -> ((AppException) error).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
		assertThat(count("processing_jobs")).isEqualTo(1);
		assertThat(count("outbox_events")).isEqualTo(1);
		assertThat(count("idempotency_records")).isEqualTo(2);
		assertThat(mapper.input(owner, first.inputSnapshotId()).content()).isEqualTo(spec.input());
	}

	@RepeatedTest(3)
	void concurrentIdempotentAndEquivalentSubmissionsCreateOneJob() throws Exception {
		var key = UUID.randomUUID();
		var spec = spec(2, "probe");
		var sameKey = concurrent(() -> jobs.submit(owner, key, spec), () -> jobs.submit(owner, key, spec));
		assertThat(sameKey.get(0).id()).isEqualTo(sameKey.get(1).id());
		var another = spec(2, "probe");
		var equivalent = concurrent(() -> jobs.submit(owner, UUID.randomUUID(), another), () -> jobs.submit(owner, UUID.randomUUID(), another));
		assertThat(equivalent.get(0).id()).isEqualTo(equivalent.get(1).id());
		assertThat(count("processing_jobs")).isEqualTo(2);
		assertThat(count("outbox_events")).isEqualTo(2);
		assertThat(count("idempotency_records")).isEqualTo(3);
	}

	@RepeatedTest(3)
	void concurrentClaimsAndDuplicateMessagesNeverPublishTwoResults() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var event = event(job, 1);
		var claims = concurrent(() -> jobs.claim(event, UUID.randomUUID()), () -> jobs.claim(event, UUID.randomUUID()));
		assertThat(claims).extracting(Claim::status).containsExactlyInAnyOrder(ClaimStatus.ACQUIRED, ClaimStatus.BUSY);
		var lease = claims.stream().filter(claim -> claim.status() == ClaimStatus.ACQUIRED).findFirst().orElseThrow().lease();
		assertThat(jobs.complete(lease, "{\"value\":1}")).isEqualTo(FinishStatus.COMMITTED);
		var saved = jobs.get(owner, job.id());
		var runner = new JobWorker(jobs, Map.of("probe", input -> { throw new AssertionError("Duplicate delivery executed"); }), UUID.randomUUID(), json);
		assertThat(runner.process(event).claim()).isEqualTo(ClaimStatus.DUPLICATE);
		assertThat(jobs.complete(lease, "{\"value\":1}")).isEqualTo(FinishStatus.DUPLICATE);
		assertThatThrownBy(() -> jobs.complete(lease, "{\"value\":2}")).isInstanceOf(AppException.class)
			.extracting(error -> ((AppException) error).code()).isEqualTo("JOB_RESULT_CONFLICT");
		assertThat(jobs.get(owner, job.id())).isEqualTo(saved);
		assertThat(saved.steps().getFirst().attempt()).isEqualTo(1);
	}

	@Test
	void expiredLeaseTakeoverFencesLateResultsAndHeartbeats() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(3, "probe"));
		var old = jobs.claim(event(job, 1), UUID.randomUUID()).lease();
		expire(old.event().stepId());
		assertThat(jobs.renew(old)).isFalse();
		assertThat(jobs.expiredJobs(100)).contains(job.id());
		assertThat(jobs.recover(job.id())).isTrue();
		assertThat(jobs.complete(old, "{\"late\":true}")).isEqualTo(FinishStatus.STALE);
		var retry = jobs.get(owner, job.id());
		assertThat(retry.state()).isEqualTo(JobState.RETRY_WAIT);
		assertThat(retry.steps().getFirst().attempt()).isEqualTo(1);
		assertThat(retry.steps().getFirst().lastError()).isEqualTo(Failure.LEASE_EXPIRED);
		ready(retry);
		var current = jobs.claim(event(retry, 2), UUID.randomUUID()).lease();
		assertThat(current.generation()).isGreaterThan(old.generation());
		var deadline = step(job).leaseUntil();
		assertThat(jobs.renew(old)).isFalse();
		assertThat(step(job).leaseUntil()).isEqualTo(deadline);
		assertThat(jobs.complete(old, "{\"late\":true}")).isEqualTo(FinishStatus.STALE);
		assertThat(jobs.renew(current)).isTrue();
		assertThat(jobs.complete(current, "{\"current\":true}")).isEqualTo(FinishStatus.COMMITTED);
		var result = step(job).resultId();
		assertThat(jobs.complete(old, "{\"late\":true}")).isEqualTo(FinishStatus.STALE);
		assertThat(step(job).resultId()).isEqualTo(result);
		assertThat(step(job).resultJson()).isEqualTo("{\"current\":true}");
	}

	@Test
	void retryCountsAreDurableBoundedAndPermanentFailureDoesNotRetry() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var first = jobs.claim(event(job, 1), UUID.randomUUID()).lease();
		assertThat(jobs.fail(first, Failure.TRANSIENT_FAILURE)).isEqualTo(FinishStatus.COMMITTED);
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)+INTERVAL 60 SECOND WHERE job_id=?", job.id().toString());
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)+INTERVAL 60 SECOND WHERE job_id=? AND attempt=2", job.id().toString());
		var retry = jobs.get(owner, job.id());
		assertThat(jobs.claim(event(retry, 2), UUID.randomUUID()).status()).isEqualTo(ClaimStatus.NOT_READY);
		assertThat(outbox.claim(event(retry, 2).eventId(), UUID.randomUUID())).isNull();
		assertThat(step(job).attempt()).isEqualTo(1);
		ready(retry);
		var second = jobs.claim(event(retry, 2), UUID.randomUUID()).lease();
		jobs.fail(second, Failure.TRANSIENT_FAILURE);
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.FAILED);
		assertThat(step(job).attempt()).isEqualTo(2);
		assertThat(jobs.get(owner, job.id()).dispatches()).hasSize(2);
		assertThat(jobs.recover(job.id())).isFalse();

		var permanent = jobs.submit(owner, UUID.randomUUID(), spec(5, "first", "second"));
		jobs.fail(jobs.claim(event(permanent, 1), UUID.randomUUID()).lease(), Failure.PERMANENT_FAILURE);
		assertThat(jobs.get(owner, permanent.id()).state()).isEqualTo(JobState.FAILED);
		assertThat(jobs.get(owner, permanent.id()).dispatches()).hasSize(1);
		assertThat(jobs.get(owner, permanent.id()).steps()).extracting(StepView::state).containsExactly(StepState.FAILED, StepState.CANCELLED);

		var exhausted = jobs.submit(owner, UUID.randomUUID(), spec(1, "probe"));
		var finalLease = jobs.claim(event(exhausted, 1), UUID.randomUUID()).lease();
		expire(finalLease.event().stepId());
		assertThat(jobs.recover(exhausted.id())).isTrue();
		assertThat(jobs.get(owner, exhausted.id()).state()).isEqualTo(JobState.FAILED);
		assertThat(jobs.get(owner, exhausted.id()).dispatches()).hasSize(1);
	}

	@Test
	void resultCheckpointAndNextOutboxEventRollBackTogether() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "first", "second"));
		var lease = jobs.claim(event(job, 1), UUID.randomUUID()).lease();
		transaction.executeWithoutResult(status -> {
			assertThat(jobs.complete(lease, "{\"stage\":\"first\"}")).isEqualTo(FinishStatus.COMMITTED);
			assertThat(jobs.get(owner, job.id()).dispatches()).hasSize(2);
			status.setRollbackOnly();
		});
		var rolledBack = jobs.get(owner, job.id());
		assertThat(rolledBack.state()).isEqualTo(JobState.RUNNING);
		assertThat(rolledBack.steps()).extracting(StepView::state).containsExactly(StepState.RUNNING, StepState.BLOCKED);
		assertThat(rolledBack.steps().getFirst().resultId()).isNull();
		assertThat(rolledBack.dispatches()).hasSize(1);
		assertThat(jobs.complete(lease, "{\"stage\":\"first\"}")).isEqualTo(FinishStatus.COMMITTED);
		assertThat(jobs.get(owner, job.id()).dispatches()).hasSize(2);
	}

	@RepeatedTest(3)
	void cancellationVersusCompletionHasOneWinnerAndSuccessfulCancelFencesPublication() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var lease = jobs.claim(event(job, 1), UUID.randomUUID()).lease();
		var version = jobs.get(owner, job.id()).version();
		var results = concurrent(() -> {
			try { return jobs.cancel(owner, job.id(), version).state().name(); }
			catch (AppException conflict) {
				assertThat(conflict.code()).isEqualTo("VERSION_CONFLICT");
				return conflict.code();
			}
		}, () -> jobs.complete(lease, "{\"race\":\"completed\"}").name());
		assertThat(results).isIn(
			List.of("CANCELLED", "STALE"),
			List.of("VERSION_CONFLICT", "COMMITTED"));
		var finalJob = jobs.get(owner, job.id());
		if (finalJob.state() == JobState.CANCELLED) {
			assertThat(step(job).resultId()).isNull();
			assertThat(jobs.complete(lease, "{\"late\":true}")).isEqualTo(FinishStatus.STALE);
		} else {
			assertThat(finalJob.state()).isEqualTo(JobState.COMPLETED);
			assertThat(step(job).resultJson()).isEqualTo("{\"race\":\"completed\"}");
		}
	}

	@Test
	void invalidatedInputCannotBeReactivatedOrPublishedByALateWorker() {
		var key = UUID.randomUUID();
		var spec = spec(2, "first", "second");
		var job = jobs.submit(owner, key, spec);
		var lease = jobs.claim(event(job, 1), UUID.randomUUID()).lease();
		jobs.invalidateInput(owner, job.inputSnapshotId(), job.inputRevision());
		assertThat(jobs.complete(lease, "{\"late\":true}")).isEqualTo(FinishStatus.STALE);
		assertThat(jobs.renew(lease)).isFalse();
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.EXPIRED);
		assertThat(jobs.get(owner, job.id()).inputAvailable()).isFalse();
		assertThat(jobs.get(owner, job.id()).steps()).allMatch(item -> item.resultId() == null);
		assertThat(mapper.input(owner, job.inputSnapshotId()).content()).isEqualTo(spec.input());
		assertThat(jobs.submit(owner, key, spec).id()).isEqualTo(job.id());
		assertThatThrownBy(() -> jobs.submit(owner, UUID.randomUUID(), spec)).isInstanceOf(AppException.class)
			.extracting(error -> ((AppException) error).code()).isEqualTo("JOB_INPUT_UNAVAILABLE");
		assertThat(count("idempotency_records")).isEqualTo(1);
	}

	@Test
	void ownerForeignKeysAndPersistedMessageBindingRejectForgedAssociations() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var other = user();
		assertThatThrownBy(() -> jobs.get(other, job.id())).isInstanceOf(AppException.class);
		assertThatThrownBy(() -> jobs.cancel(other, job.id(), job.version())).isInstanceOf(AppException.class);
		assertThatThrownBy(() -> jobs.invalidateInput(other, job.inputSnapshotId(), job.inputRevision())).isInstanceOf(AppException.class);
		assertThatThrownBy(() -> db.update("""
			INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,request_id,created_at,updated_at)
			SELECT ?,?,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,request_id,created_at,updated_at FROM processing_jobs WHERE id=?
			""", UUID.randomUUID().toString(), other.toString(), job.id().toString())).isInstanceOf(DataIntegrityViolationException.class);
		var original = event(job, 1);
		var forged = new Envelope(original.eventId(), original.jobId(), UUID.randomUUID(), original.inputSnapshotId(), original.inputRevision(), original.attempt(), original.requestId());
		assertThatThrownBy(() -> jobs.claim(forged, UUID.randomUUID())).isInstanceOf(AppException.class)
			.extracting(error -> ((AppException) error).code()).isEqualTo("INVALID_JOB_EVENT");
		assertThat(step(job).attempt()).isZero();
	}

	@Test
	void productionEncoderPreservesWorkerAndPublisherOutcomesWithOneTrustedTraceContext() {
		var workerLogger = (Logger) LoggerFactory.getLogger(JobWorker.class);
		var publisherLogger = (Logger) LoggerFactory.getLogger(OutboxDispatcher.class);
		var rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
		if (!(rootLogger.getAppender("CONSOLE") instanceof ConsoleAppender<ILoggingEvent> console)) {
			throw new IllegalStateException("The production console encoder is required");
		}
		var job = jobs.submit(owner, UUID.randomUUID(), new Spec("synthetic", "v1",
			"{\"private\":\"synthetic-private-input\"}", List.of("probe"), 2));
		var event = event(job, 1);
		var captured = new ListAppender<ILoggingEvent>() {
			@Override protected void append(ILoggingEvent event) {
				event.prepareForDeferredProcessing();
				super.append(event);
			}
		};
		captured.start();
		workerLogger.addAppender(captured);
		publisherLogger.addAppender(captured);
		var previous = MDC.getCopyOfContextMap();
		try {
			MDC.setContextMap(Map.of("request_id", "caller-request", "job_id", "caller-job",
				"step_id", "caller-step", "event_id", "caller-event", "sentinel", "retained"));
			var caller = MDC.getCopyOfContextMap();
			var worker = new JobWorker(jobs, Map.of("probe", lease -> "{\"private\":\"synthetic-private-output\"}"), UUID.randomUUID(), json);
			var dispatcher = new OutboxDispatcher(outbox, message -> {
				assertThat(worker.process(message).persistence()).isEqualTo(FinishStatus.COMMITTED);
				return Confirmation.CONFIRMED;
			}, UUID.randomUUID());
			assertThat(dispatcher.dispatch(event.eventId())).isEqualTo(Outcome.CONFIRMED);
			assertThat(worker.process(event).claim()).isEqualTo(ClaimStatus.DUPLICATE);
			assertThat(MDC.getCopyOfContextMap()).containsExactlyInAnyOrderEntriesOf(caller);
		} finally {
			workerLogger.detachAppender(captured);
			publisherLogger.detachAppender(captured);
			captured.stop();
			if (previous == null) MDC.clear(); else MDC.setContextMap(previous);
		}
		assertThat(captured.list).hasSize(3);
		for (var logged : captured.list) {
			var encoded = new String(console.getEncoder().encode(logged), StandardCharsets.UTF_8);
			var fields = json.readTree(encoded);
			assertThat(fields.get("job_id").asString()).isEqualTo(job.id().toString());
			assertThat(fields.get("request_id").asString()).isEqualTo(event.requestId().toString());
			assertThat(fields.get("step_id").asString()).isEqualTo(event.stepId().toString());
			assertThat(fields.get("event_id").asString()).isEqualTo(event.eventId().toString());
			assertThat(fields.get("sentinel").asString()).isEqualTo("retained");
			assertThat(encoded).doesNotContain("caller-request", "synthetic-private-input", "synthetic-private-output");
		}
	}

	@Test
	void lostPublisherConfirmationResendsSameEventWithoutRepeatingWorkOrHoldingLocks() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var event = event(job, 1);
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var executions = new AtomicInteger();
		var worker = new JobWorker(jobs, Map.of("probe", lease -> {
			executions.incrementAndGet();
			return "{\"ok\":true}";
		}), UUID.randomUUID(), json);
		var dispatcher = new OutboxDispatcher(outbox, message -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			assertThat(message).isEqualTo(event);
			assertThat(json.writeValueAsString(message)).doesNotContain("synthetic-private-input");
			entered.countDown();
			await(release);
			return Confirmation.UNKNOWN;
		}, UUID.randomUUID());
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var publishing = executor.submit(() -> dispatcher.dispatch(event.eventId()));
			try {
				assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
				assertThat(executor.submit(() -> outbox.claim(event.eventId(), UUID.randomUUID())).get(3, TimeUnit.SECONDS)).isNull();
				assertThat(worker.process(event).persistence()).isEqualTo(FinishStatus.COMMITTED);
				assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.COMPLETED);
			} finally { release.countDown(); }
			assertThat(publishing.get(10, TimeUnit.SECONDS)).isEqualTo(Outcome.RETRY_OR_EXHAUSTED);
		}
		publicationReady(event.eventId());
		var replay = new OutboxDispatcher(outbox, message -> {
			assertThat(message).isEqualTo(event);
			assertThat(worker.process(message).claim()).isEqualTo(ClaimStatus.DUPLICATE);
			return Confirmation.CONFIRMED;
		}, UUID.randomUUID());
		assertThat(replay.dispatch(event.eventId())).isEqualTo(Outcome.CONFIRMED);
		assertThat(executions.get()).isEqualTo(1);
		var dispatch = jobs.get(owner, job.id()).dispatches().getFirst();
		assertThat(dispatch.id()).isEqualTo(event.eventId());
		assertThat(dispatch.publishAttempts()).isEqualTo(2);
		assertThat(dispatch.state()).isEqualTo(PublishState.PUBLISHED);
	}

	@Test
	void publisherLeasesFenceLateConfirmationsAndPublicationRetriesAreFinite() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var id = event(job, 1).eventId();
		var first = outbox.claim(id, UUID.randomUUID());
		db.update("UPDATE outbox_events SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=?", id.toString());
		var second = outbox.claim(id, UUID.randomUUID());
		assertThat(second.event()).isEqualTo(first.event());
		assertThat(second.generation()).isGreaterThan(first.generation());
		assertThat(outbox.confirmed(first)).isFalse();
		assertThat(outbox.rejected(second, PublishFailure.UNKNOWN)).isTrue();
		for (var attempt = 3; attempt <= 8; attempt++) {
			publicationReady(id);
			var publication = outbox.claim(id, UUID.randomUUID());
			assertThat(publication).isNotNull();
			assertThat(outbox.rejected(publication, PublishFailure.NACKED)).isTrue();
		}
		var finalEvent = jobs.get(owner, job.id()).dispatches().getFirst();
		assertThat(finalEvent.state()).isEqualTo(PublishState.FAILED);
		assertThat(finalEvent.publishAttempts()).isEqualTo(8);
		assertThat(finalEvent.lastError()).isEqualTo(PublishFailure.NACKED);
		assertThat(outbox.due(100)).doesNotContain(id);
		assertThat(outbox.claim(id, UUID.randomUUID())).isNull();
		assertThat(outbox.confirmed(first)).isFalse();
	}

	@Test
	void recoveryRetainsEventAndAuditAcrossBoundedWindowsAndAFreshWorkerProcess() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var original = event(job, 1);
		var old = exhaustPublication(original.eventId(), PublishFailure.NACKED);
		var request = UUID.randomUUID();
		JobView recovered;
		MDC.put("request_id", request.toString());
		try { recovered = jobs.retryDispatch(owner, job.id(), original.eventId(), job.version()); }
		finally { MDC.remove("request_id"); }
		assertThat(recovered.version()).isEqualTo(job.version() + 1);
		assertThat(recovered.steps().getFirst().attempt()).isZero();
		assertThat(recovered.dispatches().getFirst().publishAttempts()).isEqualTo(8);
		assertThat(recovered.dispatches().getFirst().publishLimit()).isEqualTo(16);
		assertThat(mapper.envelope(original.eventId())).isEqualTo(original);
		assertThat(db.queryForObject("SELECT request_id FROM outbox_recoveries WHERE event_id=?", String.class, original.eventId().toString())).isEqualTo(request.toString());
		assertThat(db.queryForObject("SELECT job_version FROM outbox_recoveries WHERE event_id=?", Long.class, original.eventId().toString())).isEqualTo(job.version());

		exhaustPublication(original.eventId(), PublishFailure.UNKNOWN);
		var exhaustedAgain = jobs.get(owner, job.id());
		assertThat(exhaustedAgain.dispatches().getFirst().state()).isEqualTo(PublishState.FAILED);
		assertThat(exhaustedAgain.dispatches().getFirst().publishAttempts()).isEqualTo(16);
		assertThat(outbox.claim(original.eventId(), UUID.randomUUID())).isNull();
		var second = jobs.retryDispatch(owner, job.id(), original.eventId(), exhaustedAgain.version());
		assertThat(second.dispatches().getFirst().publishLimit()).isEqualTo(24);
		assertThat(db.queryForList("SELECT previous_publish_attempts FROM outbox_recoveries WHERE event_id=? ORDER BY publish_limit",
			Integer.class, original.eventId().toString())).containsExactly(8, 16);
		assertThat(db.queryForList("SELECT previous_error FROM outbox_recoveries WHERE event_id=? ORDER BY publish_limit",
			String.class, original.eventId().toString())).containsExactly("NACKED", "UNKNOWN");

		var current = outbox.claim(original.eventId(), UUID.randomUUID());
		assertThat(current).isNotNull();
		assertThat(current.event()).isEqualTo(original);
		assertThat(current.generation()).isGreaterThan(old.generation());
		assertThat(outbox.confirmed(old)).isFalse();
		assertThat(outbox.rejected(old, PublishFailure.UNROUTABLE)).isFalse();
		assertThat(outbox.confirmed(current)).isTrue();
		finish(process("run", current.event()), 0);
		var completed = jobs.get(owner, job.id());
		assertThat(completed.state()).isEqualTo(JobState.COMPLETED);
		assertThat(completed.steps().getFirst().attempt()).isEqualTo(1);
		assertThat(completed.steps().getFirst().maxAttempts()).isEqualTo(2);
		assertThat(completed.dispatches()).hasSize(1);
		assertThat(completed.dispatches().getFirst().publishAttempts()).isEqualTo(17);
		assertThat(count("outbox_recoveries")).isEqualTo(2);
	}

	@Test
	void recoveryBudgetAuditAndJobVersionRollBackTogether() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var id = event(job, 1).eventId();
		exhaustPublication(id, PublishFailure.UNROUTABLE);
		var before = jobs.get(owner, job.id());
		transaction.executeWithoutResult(status -> {
			assertThat(jobs.retryDispatch(owner, job.id(), id, before.version()).dispatches().getFirst().publishLimit()).isEqualTo(16);
			assertThat(count("outbox_recoveries")).isEqualTo(1);
			status.setRollbackOnly();
		});
		assertThat(jobs.get(owner, job.id())).isEqualTo(before);
		assertThat(count("outbox_recoveries")).isZero();
		assertThat(jobs.retryDispatch(owner, job.id(), id, before.version()).version()).isEqualTo(before.version() + 1);
		assertThat(count("outbox_recoveries")).isEqualTo(1);
	}

	@Test
	void publicationRecoveryDoesNotBypassTheExecutionRetryDeadlineOrAttemptBudget() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var first = jobs.claim(event(job, 1), UUID.randomUUID()).lease();
		jobs.fail(first, Failure.TRANSIENT_FAILURE);
		var retry = jobs.get(owner, job.id());
		var event = event(retry, 2);
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)+INTERVAL 60 SECOND WHERE id=?", event.stepId().toString());
		exhaustPublication(event.eventId(), PublishFailure.NACKED);
		var deadline = step(job).nextAttemptAt();
		var recovered = jobs.retryDispatch(owner, job.id(), event.eventId(), retry.version());
		var dispatch = recovered.dispatches().stream().filter(item -> item.id().equals(event.eventId())).findFirst().orElseThrow();
		assertThat(dispatch.availableAt()).isEqualTo(deadline);
		assertThat(outbox.claim(event.eventId(), UUID.randomUUID())).isNull();
		assertThat(jobs.claim(event, UUID.randomUUID()).status()).isEqualTo(ClaimStatus.NOT_READY);
		assertThat(step(job).attempt()).isEqualTo(1);
		ready(recovered);
		var publication = outbox.claim(event.eventId(), UUID.randomUUID());
		assertThat(publication).isNotNull();
		assertThat(outbox.confirmed(publication)).isTrue();
		var last = jobs.claim(event, UUID.randomUUID()).lease();
		assertThat(last).isNotNull();
		jobs.fail(last, Failure.TRANSIENT_FAILURE);
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.FAILED);
		assertThat(step(job).attempt()).isEqualTo(2);
		assertThat(jobs.get(owner, job.id()).dispatches()).hasSize(2);
	}

	@RepeatedTest(3)
	void concurrentRecoveryOfOneVersionGrantsOnlyOneAdditionalWindow() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var id = event(job, 1).eventId();
		exhaustPublication(id, PublishFailure.NACKED);
		Callable<String> retry = () -> {
			try { jobs.retryDispatch(owner, job.id(), id, job.version()); return "RECOVERED"; }
			catch (AppException conflict) { return conflict.code(); }
		};
		assertThat(concurrent(retry, retry)).containsExactlyInAnyOrder("RECOVERED", "VERSION_CONFLICT");
		var saved = jobs.get(owner, job.id());
		assertThat(saved.version()).isEqualTo(job.version() + 1);
		assertThat(saved.dispatches().getFirst().publishLimit()).isEqualTo(16);
		assertThat(saved.dispatches().getFirst().publishAttempts()).isEqualTo(8);
		assertThat(count("outbox_recoveries")).isEqualTo(1);
	}

	@ParameterizedTest
	@ValueSource(strings = {"completed", "cancelled", "expired", "running", "obsolete", "checkpoint", "failed"})
	void aFailedPublicationCannotReactivateAnIneligibleStage(String state) {
		var job = jobs.submit(owner, UUID.randomUUID(), state.equals("checkpoint") ? spec(2, "first", "second") : spec(2, "probe"));
		var event = event(job, 1);
		exhaustPublication(event.eventId(), PublishFailure.UNKNOWN);
		switch (state) {
			case "cancelled" -> jobs.cancel(owner, job.id(), job.version());
			case "expired" -> jobs.invalidateInput(owner, job.inputSnapshotId(), job.inputRevision());
			default -> {
				var lease = jobs.claim(event, UUID.randomUUID()).lease();
				assertThat(lease).isNotNull();
				switch (state) {
					case "completed", "checkpoint" -> jobs.complete(lease, "{\"committed\":true}");
					case "obsolete" -> jobs.fail(lease, Failure.TRANSIENT_FAILURE);
					case "failed" -> jobs.fail(lease, Failure.PERMANENT_FAILURE);
					case "running" -> {}
					default -> throw new AssertionError("Unexpected test state");
				}
			}
		}
		var before = jobs.get(owner, job.id());
		assertThatThrownBy(() -> jobs.retryDispatch(owner, job.id(), event.eventId(), before.version())).isInstanceOf(AppException.class)
			.extracting(error -> ((AppException) error).code()).isEqualTo("JOB_DISPATCH_NOT_RETRYABLE");
		assertThat(jobs.get(owner, job.id())).isEqualTo(before);
		assertThat(count("outbox_recoveries")).isZero();
	}

	@RepeatedTest(3)
	void recoveryRacesCancellationThroughTheSameJobVersionAndCannotExecuteAfterCancellation() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var event = event(job, 1);
		exhaustPublication(event.eventId(), PublishFailure.NACKED);
		var outcomes = concurrent(() -> {
			try { jobs.retryDispatch(owner, job.id(), event.eventId(), job.version()); return "RECOVERED"; }
			catch (AppException conflict) { return conflict.code(); }
		}, () -> {
			try { return jobs.cancel(owner, job.id(), job.version()).state().name(); }
			catch (AppException conflict) { return conflict.code(); }
		});
		assertThat(outcomes).isIn(List.of("RECOVERED", "VERSION_CONFLICT"), List.of("VERSION_CONFLICT", "CANCELLED"));
		assertThat(count("outbox_recoveries")).isEqualTo(outcomes.getFirst().equals("RECOVERED") ? 1 : 0);
		var current = jobs.get(owner, job.id());
		jobs.cancel(owner, job.id(), current.version());
		var worker = new JobWorker(jobs, Map.of("probe", lease -> { throw new AssertionError("Cancelled work must not execute"); }), UUID.randomUUID(), json);
		assertThat(worker.process(event).claim()).isEqualTo(ClaimStatus.STALE);
		assertThat(step(job).attempt()).isZero();
		assertThat(step(job).resultId()).isNull();
	}

	@Test
	void actualProcessCrashAndNewWorkerResumeFromDurableAttemptAndLease() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var first = process("halt-after-claim", event(job, 1));
		finish(first, 86);
		assertThat(step(job).state()).isEqualTo(StepState.RUNNING);
		assertThat(step(job).attempt()).isEqualTo(1);
		expire(step(job).id());
		assertThat(jobs.recover(job.id())).isTrue();
		ready(jobs.get(owner, job.id()));
		var second = process("run", event(jobs.get(owner, job.id()), 2));
		finish(second, 0);
		assertThat(second.process().pid()).isNotEqualTo(first.process().pid()).isNotEqualTo(ProcessHandle.current().pid());
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.COMPLETED);
		assertThat(step(job).attempt()).isEqualTo(2);
		assertThat(step(job).generation()).isEqualTo(2);
	}

	@Test
	void earlyDeliveryRearmsTheSameEventAndFencesALatePublisherWithoutResettingEitherBudget() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var event = event(job, 1);
		var publishing = outbox.claim(event.eventId(), UUID.randomUUID());
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND WHERE id=?", event.stepId().toString());
		assertThat(jobs.claim(event, UUID.randomUUID()).status()).isEqualTo(ClaimStatus.NOT_READY);
		assertThat(jobs.deferDelivery(event)).isEqualTo(PublishState.PENDING);
		assertThat(outbox.confirmed(publishing)).isFalse();
		assertThat(outbox.due(100)).doesNotContain(event.eventId());
		assertThat(step(job).attempt()).isZero();
		assertThat(jobs.get(owner, job.id()).dispatches()).singleElement().satisfies(dispatch -> {
			assertThat(dispatch.id()).isEqualTo(event.eventId());
			assertThat(dispatch.publishAttempts()).isEqualTo(1);
			assertThat(dispatch.publishLimit()).isEqualTo(8);
		});
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=?", event.stepId().toString());
		publicationReady(event.eventId());
		assertThat(outbox.confirmed(outbox.claim(event.eventId(), UUID.randomUUID()))).isTrue();
		var result = new JobWorker(jobs, Map.of("probe", input -> "{}"), UUID.randomUUID(), json).process(event);
		assertThat(result.persistence()).isEqualTo(FinishStatus.COMMITTED);
		assertThat(step(job).attempt()).isEqualTo(1);
		assertThat(jobs.deferDelivery(event)).isNull();
	}

	@Test
	void earlyDeliveryAtThePublicationLimitRequiresTheExistingExplicitRecoveryAction() {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "probe"));
		var event = event(job, 1);
		for (var attempt = 0; attempt < 7; attempt++) {
			publicationReady(event.eventId());
			outbox.rejected(outbox.claim(event.eventId(), UUID.randomUUID()), PublishFailure.UNKNOWN);
		}
		publicationReady(event.eventId());
		var last = outbox.claim(event.eventId(), UUID.randomUUID());
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND WHERE id=?", event.stepId().toString());
		assertThat(jobs.deferDelivery(event)).isEqualTo(PublishState.FAILED);
		assertThat(outbox.confirmed(last)).isFalse();
		assertThat(outbox.due(100)).doesNotContain(event.eventId());
		var current = jobs.get(owner, job.id());
		var recovered = jobs.retryDispatch(owner, job.id(), event.eventId(), current.version());
		assertThat(recovered.dispatches()).singleElement().satisfies(dispatch -> {
			assertThat(dispatch.id()).isEqualTo(event.eventId());
			assertThat(dispatch.publishAttempts()).isEqualTo(8);
			assertThat(dispatch.publishLimit()).isEqualTo(16);
			assertThat(dispatch.state()).isEqualTo(PublishState.PENDING);
		});
		assertThat(step(job).attempt()).isZero();
		assertThat(count("outbox_recoveries")).isEqualTo(1);
	}

	@Test
	void aDifferentJvmReadsCommittedCheckpointBeforeRunningTheNextStage() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "first", "second"));
		var first = process("run", event(job, 1));
		finish(first, 0);
		var partial = jobs.get(owner, job.id());
		var checkpoint = partial.steps().getFirst().resultId();
		assertThat(partial.state()).isEqualTo(JobState.QUEUED);
		assertThat(checkpoint).isNotNull();
		var next = mapper.envelope(partial.dispatches().stream().filter(item -> !item.stepId().equals(partial.steps().getFirst().id())).findFirst().orElseThrow().id());
		var second = process("run", next);
		finish(second, 0);
		assertThat(second.process().pid()).isNotEqualTo(first.process().pid());
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.COMPLETED);
		assertThat(jobs.get(owner, job.id()).steps().getFirst().resultId()).isEqualTo(checkpoint);
		var finalResult = mapper.steps(owner, job.id()).get(1).resultJson();
		assertThat(json.readTree(finalResult).get("prior_result").asString()).isEqualTo(checkpoint.toString());
		assertThat(mapper.steps(owner, job.id())).extracting(Step::attempt).containsExactly(1, 1);
	}

	@Test
	void runningWorkerRenewsItsLeaseWhileTheHandlerIsBlockedOutsideTransactions() throws Exception {
		var job = jobs.submit(owner, UUID.randomUUID(), spec(2, "hold"));
		var child = process("hold", event(job, 1));
		try {
			until(() -> step(job).state() == StepState.RUNNING, Duration.ofSeconds(20));
			var initial = step(job).leaseUntil();
			until(() -> step(job).leaseUntil().isAfter(initial), Duration.ofSeconds(18));
			var renewed = step(job).leaseUntil();
			assertThat(Duration.between(initial, renewed)).isGreaterThan(Duration.ofSeconds(8));
			assertThat(step(job).attempt()).isEqualTo(1);
			child.process().getOutputStream().write('x');
			child.process().getOutputStream().flush();
			finish(child, 0);
			assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.COMPLETED);
		} finally {
			if (child.process().isAlive()) {
				child.process().destroyForcibly();
				assertThat(child.process().waitFor(10, TimeUnit.SECONDS)).isTrue();
			}
		}
	}

	private UUID user() {
		var id = UUID.randomUUID();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,'unused-synthetic-hash','Synthetic job test','UTC',UTC_TIMESTAMP(6))",
			id.toString(), "job-it-" + id);
		return id;
	}

	private Spec spec(int attempts, String... steps) {
		return new Spec("synthetic", "v1", "{\"source\":\"synthetic-private-input\",\"revision\":\"" + UUID.randomUUID() + "\"}", List.of(steps), attempts);
	}
	private Step step(JobView job) { return mapper.steps(owner, job.id()).getFirst(); }
	private Envelope event(JobView job, int attempt) {
		return mapper.envelope(job.dispatches().stream().filter(item -> item.attempt() == attempt && item.stepId().equals(job.steps().getFirst().id())).findFirst().orElseThrow().id());
	}
	private void expire(UUID step) { db.update("UPDATE job_steps SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=?", step.toString()); }
	private void ready(JobView job) {
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", job.id().toString());
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", job.id().toString());
	}
	private void publicationReady(UUID id) {
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=? AND state='PENDING'", id.toString());
	}
	private Publication exhaustPublication(UUID id, PublishFailure failure) {
		Publication last = null;
		for (var attempt = 0; attempt < 8; attempt++) {
			publicationReady(id);
			last = outbox.claim(id, UUID.randomUUID());
			assertThat(last).isNotNull();
			assertThat(outbox.rejected(last, failure)).isTrue();
		}
		return last;
	}
	private long count(String table) {
		if (!List.of("job_input_snapshots", "processing_jobs", "job_steps", "outbox_events", "outbox_recoveries", "idempotency_records").contains(table)) throw new IllegalArgumentException();
		return db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=?", Long.class, owner.toString());
	}
	private <T> List<T> concurrent(Callable<T> left, Callable<T> right) throws Exception {
		var gate = new CountDownLatch(1);
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var one = executor.submit(() -> { await(gate); return left.call(); });
			var two = executor.submit(() -> { await(gate); return right.call(); });
			gate.countDown();
			return List.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS));
		}
	}
	private static void await(CountDownLatch latch) {
		try { if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test gate timed out"); }
		catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("Test gate interrupted", interrupted); }
	}
	private record Child(Process process, Path output, String mode) {}
	private Child process(String mode, Envelope event) throws Exception {
		var classpath = System.getProperty("surefire.test.class.path");
		if (classpath == null || classpath.isBlank()) throw new IllegalStateException("Maven test classpath is required");
		var output = Path.of("target", "jobs-worker-" + UUID.randomUUID() + ".log");
		var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
			"-cp", classpath, WorkerProcessProbe.class.getName(), mode, event.eventId().toString());
		return new Child(command.redirectErrorStream(true).redirectOutput(output.toFile()).start(), output, mode);
	}
	private void finish(Child child, int expected) throws Exception {
		try {
			assertThat(child.process().waitFor(40, TimeUnit.SECONDS)).as("Child output: %s", child.output()).isTrue();
			assertThat(child.process().exitValue()).as("Child output: %s", child.output()).isEqualTo(expected);
			Files.writeString(Path.of(child.output() + ".json"), json.writeValueAsString(Map.of(
				"pid", child.process().pid(), "parent_pid", ProcessHandle.current().pid(), "mode", child.mode(), "exit_code", child.process().exitValue())));
		} finally {
			if (child.process().isAlive()) {
				child.process().destroyForcibly();
				assertThat(child.process().waitFor(10, TimeUnit.SECONDS)).isTrue();
			}
		}
	}
	private static void until(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
		var deadline = System.nanoTime() + timeout.toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() >= deadline) throw new AssertionError("Timed out waiting for persisted worker state");
			TimeUnit.MILLISECONDS.sleep(50);
		}
	}
}
