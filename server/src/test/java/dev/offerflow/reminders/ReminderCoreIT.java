package dev.offerflow.reminders;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationModels;
import dev.offerflow.calendar.CalendarModels;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.*;
import dev.offerflow.reminders.ReminderModels.*;
import static org.assertj.core.api.Assertions.*;

/** Real MySQL and production services; scans and transport outcomes are explicit test invocations, not Quartz evidence. */
@SpringBootTest
@ActiveProfiles("integration")
class ReminderCoreIT {
	@Autowired ReminderService reminders;
	@Autowired ReminderMapper mapper;
	@Autowired ReminderMaintenance scans;
	@Autowired NotificationService notifications;
	@Autowired CalendarService calendar;
	@Autowired JobService jobs;
	@Autowired JobMapper jobMapper;
	@Autowired OutboxService outbox;
	@Autowired JdbcTemplate db;
	@Autowired JsonMapper json;
	@Autowired PlatformTransactionManager transactions;
	private final List<UUID> owners = new ArrayList<>();
	private UUID owner, application, interview;

	@BeforeEach void fixture() {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("offerflow_test");
		owner = user();
		application = application(owner);
		interview = interview(owner, application);
	}

	@AfterEach void cleanup() {
		for (var id : owners) {
			for (var table : List.of("notifications", "reminder_runs", "interview_reminders", "interview_reminder_settings",
					"outbox_recoveries", "outbox_events", "job_steps", "processing_jobs", "job_input_snapshots",
					"idempotency_records", "calendar_events", "calendar_state", "interviews", "applications")) {
				db.update("DELETE FROM " + table + " WHERE owner_id=?", id.toString());
			}
			db.update("DELETE FROM users WHERE id=?", id.toString());
		}
	}

	@Test void defaultsOffAndSettingsBeforeBookingAreOwnedVersionedAndNotAutomaticNotifications() {
		var initial = reminders.settings(owner, application, interview);
		assertThat(initial.minutes()).isEmpty();
		assertThat(initial.reminders()).isEmpty();
		assertThat(count("interview_reminder_settings")).isZero();
		var saved = save(List.of(60), 0);
		assertThat(saved.version()).isEqualTo(1);
		assertThat(saved.reminders()).isEmpty();
		var event = booking(interview, jobMapper.now().plusSeconds(1800));
		var planned = reminders.settings(owner, application, interview);
		assertThat(planned.reminders()).hasSize(1);
		assertThat(planned.reminders().getFirst().state()).isEqualTo(State.PENDING);
		assertThat(planned.reminders().getFirst().dueAt()).isEqualTo(event.startsAt().minusSeconds(3600));
		assertThat(count("processing_jobs")).isZero();
		assertCode(() -> save(List.of(), 0), "VERSION_CONFLICT");
		assertCode(() -> reminders.settings(user(), application, interview), "NOT_FOUND");
		var other = user();
		assertCode(() -> reminders.save(other, application, interview, new SettingsInput(List.of(60), 0L)), "NOT_FOUND");
		assertThatThrownBy(() -> db.update("UPDATE interview_reminder_settings SET owner_id=? WHERE interview_id=?", other.toString(), interview.toString()))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThat(notifications.unread(owner).unreadCount()).isZero();
	}

	@Test void scanEnqueueAndCalendarEligibilityChangesRollBackTogetherWithTheirDependentRows() {
		booking(interview, jobMapper.now().plusSeconds(1800));
		var tx = new TransactionTemplate(transactions);
		tx.executeWithoutResult(status -> { save(List.of(60), 0); status.setRollbackOnly(); });
		assertThat(count("interview_reminder_settings")).isZero();
		assertThat(count("interview_reminders")).isZero();
		var row = save(List.of(60), 0).reminders().getFirst();
		tx.executeWithoutResult(status -> {
			assertThat(reminders.advance(owner, row.id())).isTrue();
			assertThat(count("outbox_events")).isEqualTo(1);
			status.setRollbackOnly();
		});
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.PENDING);
		for (var table : List.of("reminder_runs", "outbox_events", "processing_jobs", "job_steps", "job_input_snapshots")) assertThat(count(table)).isZero();
		var event = calendar.event(owner, reminders.settings(owner, application, interview).interview().calendarEventId());
		tx.executeWithoutResult(status -> {
			calendar.cancelEvent(owner, event.id(), new CalendarModels.VersionInput(event.version()));
			assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.SUPERSEDED);
			status.setRollbackOnly();
		});
		assertThat(calendar.event(owner, event.id()).status()).isEqualTo(CalendarModels.Status.SCHEDULED);
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.PENDING);
	}

	@RepeatedTest(2) void concurrentScansProduceOneRunAndOutboxWhileAnUnchangedSaveCannotResetIt() throws Exception {
		var row = pending();
		var outcomes = concurrent(() -> reminders.advance(owner, row.id()), () -> reminders.advance(owner, row.id()));
		assertThat(outcomes).containsExactlyInAnyOrder(true, false);
		assertThat(count("reminder_runs")).isEqualTo(1);
		assertThat(count("processing_jobs")).isEqualTo(1);
		assertThat(count("outbox_events")).isEqualTo(1);
		var before = mapper.row(owner, row.id());
		save(List.of(60), 1);
		assertThat(mapper.row(owner, row.id())).isEqualTo(before);
		for (int i = 0; i < 10; i++) scans.scan();
		assertThat(count("reminder_runs")).isEqualTo(1);
		assertThat(count("notifications")).isZero();
	}

	@Test void aCompletedCheckpointIsRequiredAndDuplicateWorkOrScansCannotDuplicateTheInbox() {
		var row = queued();
		var event = event(row);
		var lease = jobs.claim(event, UUID.randomUUID()).lease();
		var forgedInput = new JobModels.Lease(lease.event(), lease.workerId(), lease.generation(), lease.stepName(),
			"{\"owner_id\":\"" + user() + "\"}", lease.checkpoints());
		var proposal = reminders.prepare(forgedInput);
		assertThat(json.readValue(proposal, Proof.class).reminderId()).isEqualTo(row.id());
		assertThat(reminders.advance(owner, row.id())).isFalse();
		assertThat(count("notifications")).isZero();
		assertThat(jobs.complete(lease, proposal)).isEqualTo(JobModels.FinishStatus.COMMITTED);
		assertThat(reminders.advance(owner, row.id())).isTrue();
		assertThat(worker().process(event).claim()).isEqualTo(JobModels.ClaimStatus.DUPLICATE);
		assertThat(reminders.advance(owner, row.id())).isFalse();
		assertThat(count("notifications")).isEqualTo(1);
		assertThat(notifications.unread(owner).unreadCount()).isEqualTo(1);
	}

	@Test void anExpiredOldHandlerCannotCreateANoticeEvenWhenItReturnsAfterANewerLeaseWasAcquired() throws Exception {
		var row = queued();
		var first = event(row);
		var oldReady = new CountDownLatch(1);
		var newReady = new CountDownLatch(1);
		var releaseOld = new CountDownLatch(1);
		var releaseNew = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var old = pool.submit(() -> delayed(oldReady, releaseOld).process(first));
			try {
				await(oldReady);
				db.update("UPDATE job_steps SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=?", row.jobId().toString());
				jobs.recover(row.jobId());
				dueRetry(row.jobId());
				var next = event(row);
				var current = pool.submit(() -> delayed(newReady, releaseNew).process(next));
				await(newReady);
				releaseOld.countDown();
				assertThat(old.get(10, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.STALE);
				assertThat(reminders.advance(owner, row.id())).isFalse();
				assertThat(count("notifications")).isZero();
				assertThat(jobMapper.steps(owner, row.jobId()).getFirst().resultId()).isNull();
				releaseNew.countDown();
				assertThat(current.get(10, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
				assertThat(reminders.advance(owner, row.id())).isTrue();
				assertThat(count("notifications")).isEqualTo(1);
			} finally { releaseOld.countDown(); releaseNew.countDown(); }
		}
	}

	@Test void aCompletedResultIsDiscardedAfterRescheduleOrRoundCancellation() {
		var row = queued();
		complete(row);
		var event = calendar.event(owner, row.eventId());
		var changed = calendar.editEvent(owner, event.id(), new CalendarModels.EditEvent(input(interview, event.startsAt().plusSeconds(7200)), event.version()));
		assertThat(changed.version()).isEqualTo(event.version() + 1);
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.SUPERSEDED);
		assertThat(reminders.advance(owner, row.id())).isFalse();
		assertThat(count("notifications")).isZero();
		var current = reminders.settings(owner, application, interview).reminders().getFirst();
		calendar.editInterview(owner, application, interview, new ApplicationModels.InterviewInput("Synthetic round", ApplicationModels.InterviewStatus.CANCELLED, null, 0L));
		assertThat(calendar.event(owner, event.id()).status()).isEqualTo(CalendarModels.Status.CANCELLED);
		assertThat(mapper.row(owner, current.id()).state()).isEqualTo(State.SUPERSEDED);
		assertThat(reminders.advance(owner, current.id())).isFalse();
		assertThat(count("notifications")).isZero();
	}

	@Test void completionOfARoundInvalidatesPendingRemindersAndReopeningUsesANewRun() {
		var row = queued();
		complete(row);
		calendar.editInterview(owner, application, interview, new ApplicationModels.InterviewInput("Synthetic round", ApplicationModels.InterviewStatus.COMPLETED, null, 0L));
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.INACTIVE);
		assertThat(reminders.advance(owner, row.id())).isFalse();
		calendar.editInterview(owner, application, interview, new ApplicationModels.InterviewInput("Synthetic round", ApplicationModels.InterviewStatus.PLANNED, null, 1L));
		assertThat(mapper.row(owner, row.id()).generation()).isEqualTo(1);
		reminders.advance(owner, row.id());
		var current = mapper.row(owner, row.id());
		assertThat(current.jobId()).isNotEqualTo(row.jobId());
		complete(current);
		reminders.advance(owner, row.id());
		assertThat(count("notifications")).isEqualTo(1);
		assertThat(count("reminder_runs")).isEqualTo(2);
	}

	@Test void disablingBeforeMaterializationWinsTheCalendarLockAndSuppressesTheNotification() throws Exception {
		var row = queued(); complete(row);
		var held = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var close = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
				var saved = save(List.of(), 1); held.countDown(); await(release); return saved;
			}));
			try {
				await(held);
				var started = new CountDownLatch(1);
				var project = pool.submit(() -> { started.countDown(); return reminders.advance(owner, row.id()); });
				await(started);
				assertThatThrownBy(() -> project.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
				release.countDown();
				assertThat(close.get(10, TimeUnit.SECONDS).minutes()).isEmpty();
				assertThat(project.get(10, TimeUnit.SECONDS)).isFalse();
			} finally { release.countDown(); }
		}
		assertThat(count("notifications")).isZero();
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.DISABLED);
	}

	@Test void materializingBeforeDisablePreservesTheUnreadNoticeAndDoesNotPretendToWithdrawIt() throws Exception {
		var row = queued(); complete(row);
		var held = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var project = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
				var result = reminders.advance(owner, row.id()); held.countDown(); await(release); return result;
			}));
			try {
				await(held);
				assertThat(count("notifications")).isZero();
				var started = new CountDownLatch(1);
				var close = pool.submit(() -> { started.countDown(); return save(List.of(), 1); });
				await(started);
				assertThatThrownBy(() -> close.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
				release.countDown();
				assertThat(project.get(10, TimeUnit.SECONDS)).isTrue();
				assertThat(close.get(10, TimeUnit.SECONDS).minutes()).isEmpty();
			} finally { release.countDown(); }
		}
		assertThat(notifications.unread(owner).unreadCount()).isEqualTo(1);
		var first = notices().getFirst();
		save(List.of(60), 2);
		scans.scan();
		assertThat(count("notifications")).isEqualTo(1);
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.GENERATED);
		var appointment = calendar.event(owner, row.eventId());
		calendar.cancelEvent(owner, appointment.id(), new CalendarModels.VersionInput(appointment.version()));
		assertThat(notices().getFirst().context()).isEqualTo(Context.CANCELLED);
		assertThat(notifications.unread(owner).unreadCount()).isEqualTo(1);
		assertThat(notices().getFirst().createdAt()).isEqualTo(first.createdAt());
	}

	@Test void recoveryCoalescesToOneRecentOffsetAndNeverBackfillsAnOlderOneAfterItWasGenerated() {
		booking(interview, jobMapper.now().plusSeconds(1800));
		var initial = save(List.of(1440, 60), 0);
		scans.scan();
		var rows = initial.reminders().stream().map(view -> mapper.row(owner, view.id())).toList();
		assertThat(rows.stream().map(Row::state)).containsExactly(State.COALESCED, State.QUEUED);
		complete(rows.getLast());
		scans.scan();
		assertThat(notices()).hasSize(1);
		assertThat(notices().getFirst().offsetMinutes()).isEqualTo(60);
		save(List.of(1440), 1);
		scans.scan();
		assertThat(count("notifications")).isEqualTo(1);
		assertThat(count("reminder_runs")).isEqualTo(1);
	}

	@Test void deadlineIsRecheckedAfterWaitingForAJobInputLockInsteadOfPublishingAnAlreadyStartedInterview() throws Exception {
		var start = jobMapper.now().plusSeconds(4);
		booking(interview, start);
		save(List.of(60), 0);
		scans.scan();
		var row = mapper.row(owner, reminders.settings(owner, application, interview).reminders().getFirst().id());
		complete(row);
		var held = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var blocker = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
				jobMapper.inputForUpdate(owner, jobs.get(owner, row.jobId()).inputSnapshotId());
				held.countDown(); await(release); return true;
			}));
			try {
				await(held);
				assertThat(jobMapper.now()).isBefore(start);
				var started = new CountDownLatch(1);
				var projection = pool.submit(() -> { started.countDown(); return reminders.advance(owner, row.id()); });
				await(started);
				assertThatThrownBy(() -> projection.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
				var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
				while (jobMapper.now().isBefore(start.plusMillis(20))) {
					assertThat(System.nanoTime()).isLessThan(deadline);
					Thread.sleep(25);
				}
				release.countDown();
				assertThat(blocker.get(10, TimeUnit.SECONDS)).isTrue();
				assertThat(projection.get(10, TimeUnit.SECONDS)).isTrue();
			} finally { release.countDown(); }
		}
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.EXPIRED);
		assertThat(count("notifications")).isZero();
	}

	@Test void inputInvalidationAndProjectionSerializeThroughTheSameRealDatabaseLock() throws Exception {
		var row = queued(); complete(row);
		var job = jobs.get(owner, row.jobId());
		var held = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var invalidation = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
				jobs.invalidateInput(owner, job.inputSnapshotId(), job.inputRevision());
				held.countDown(); await(release); return true;
			}));
			try {
				await(held);
				var started = new CountDownLatch(1);
				var projection = pool.submit(() -> { started.countDown(); return reminders.advance(owner, row.id()); });
				await(started);
				assertThatThrownBy(() -> projection.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
				release.countDown();
				assertThat(invalidation.get(10, TimeUnit.SECONDS)).isTrue();
				assertThat(projection.get(10, TimeUnit.SECONDS)).isTrue();
			} finally { release.countDown(); }
		}
		assertThat(mapper.row(owner, row.id()).problem()).isEqualTo(Problem.INPUT_UNAVAILABLE);
		assertThat(count("notifications")).isZero();
	}

	@Test void projectionRollsBackAtomicallyAndAnInvalidatedInputCannotLaterBeMaterialized() {
		var row = queued(); complete(row);
		new TransactionTemplate(transactions).executeWithoutResult(status -> {
			assertThat(reminders.advance(owner, row.id())).isTrue();
			assertThat(count("notifications")).isEqualTo(1);
			status.setRollbackOnly();
		});
		assertThat(count("notifications")).isZero();
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.QUEUED);
		var job = jobs.get(owner, row.jobId());
		jobs.invalidateInput(owner, job.inputSnapshotId(), job.inputRevision());
		reminders.advance(owner, row.id());
		assertThat(mapper.row(owner, row.id()).problem()).isEqualTo(Problem.INPUT_UNAVAILABLE);
		assertThat(count("notifications")).isZero();
	}

	@Test void dispatchExhaustionNeedsExplicitRecoveryAndPreservesTheSameEventAndCumulativeAttempts() {
		var row = queued();
		var eventId = event(row).eventId();
		for (int i = 0; i < 8; i++) {
			db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=? AND state='PENDING'", eventId.toString());
			var claim = outbox.claim(eventId, UUID.randomUUID());
			assertThat(claim).isNotNull();
			assertThat(outbox.rejected(claim, JobModels.PublishFailure.UNROUTABLE)).isTrue();
		}
		scans.scan();
		var failed = mapper.row(owner, row.id());
		assertThat(failed.state()).isEqualTo(State.FAILED);
		assertThat(failed.problem()).isEqualTo(Problem.DISPATCH_FAILED);
		for (int i = 0; i < 10; i++) scans.scan();
		assertThat(jobMapper.outbox(owner, row.jobId()).getFirst().publishAttempts()).isEqualTo(8);
		var key = UUID.randomUUID();
		var recovered = reminders.retry(owner, row.id(), key, new VersionInput(failed.version()));
		assertThat(reminders.retry(owner, row.id(), key, new VersionInput(failed.version()))).isEqualTo(recovered);
		assertThat(mapper.row(owner, row.id()).jobId()).isEqualTo(row.jobId());
		assertThat(event(mapper.row(owner, row.id())).eventId()).isEqualTo(eventId);
		assertThat(jobMapper.outbox(owner, row.jobId()).getFirst().publishLimit()).isEqualTo(16);
		assertThat(jobMapper.outbox(owner, row.jobId()).getFirst().publishAttempts()).isEqualTo(8);
		assertThat(count("outbox_recoveries")).isEqualTo(1);
		complete(row);
		scans.scan();
		assertThat(count("notifications")).isEqualTo(1);
	}

	@Test void anUnconfirmedDispatchCanStillCompleteAndBeMaterializedWithoutIssuingAnotherRun() {
		var row = queued();
		db.update("""
			UPDATE outbox_events SET state='FAILED',publish_attempts=publish_limit,available_at=NULL,last_error='UNKNOWN'
			WHERE job_id=?
			""", row.jobId().toString());
		// Inject the unknown publication outcome, then deliver that original envelope through the real handler.
		assertThat(reminders.advance(owner, row.id())).isTrue();
		assertThat(mapper.row(owner, row.id()).problem()).isEqualTo(Problem.DISPATCH_FAILED);
		complete(row);
		scans.scan();
		assertThat(count("notifications")).isEqualTo(1);
		assertThat(count("reminder_runs")).isEqualTo(1);
	}

	@Test void failureReasonAndDueTimeCannotBeLostThroughNullableOrInconsistentDatabaseWrites() {
		var row = queued();
		assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(() ->
			db.update("UPDATE interview_reminders SET state='FAILED',problem=NULL WHERE id=?", row.id().toString()))
			.satisfies(failure -> {
				Assertions.assertNotNull(failure.getSQLException());
				assertThat(failure.getSQLException().getErrorCode()).isEqualTo(3819);
				assertThat(failure.getSQLException().getMessage()).contains("ck_reminder_problem");
			});
		assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(() ->
			db.update("UPDATE interview_reminders SET due_at=starts_at WHERE id=?", row.id().toString()))
			.satisfies(failure -> {
				Assertions.assertNotNull(failure.getSQLException());
				assertThat(failure.getSQLException().getErrorCode()).isEqualTo(3819);
				assertThat(failure.getSQLException().getMessage()).contains("ck_reminder_due");
			});
		assertThat(mapper.row(owner, row.id()).state()).isEqualTo(State.QUEUED);
	}

	@Test void finiteExecutionFailureAndInvalidProofAreVisibleAndOnlyAnExplicitNewRunCanRecover() {
		var row = queued();
		var failing = new JobWorker(jobs, Map.of(ReminderRules.STEP, lease -> {
			throw new JobWorker.WorkFailure(JobModels.Failure.TRANSIENT_FAILURE);
		}), UUID.randomUUID(), json);
		for (int i = 0; i < 3; i++) {
			failing.process(event(row)); dueRetry(row.jobId());
		}
		scans.scan();
		var failed = mapper.row(owner, row.id());
		assertThat(jobs.get(owner, row.jobId()).state()).isEqualTo(JobModels.JobState.FAILED);
		assertThat(failed.problem()).isEqualTo(Problem.EXECUTION_FAILED);
		save(List.of(60), 1);
		assertThat(mapper.row(owner, row.id()).jobId()).isEqualTo(row.jobId());
		var retry = reminders.retry(owner, row.id(), UUID.randomUUID(), new VersionInput(failed.version()));
		var second = mapper.row(owner, retry.id());
		assertThat(second.jobId()).isNotEqualTo(row.jobId());
		var lease = jobs.claim(event(second), UUID.randomUUID()).lease();
		jobs.complete(lease, "{\"reminder_id\":\"" + UUID.randomUUID() + "\"}");
		scans.scan();
		assertThat(mapper.row(owner, row.id()).problem()).isEqualTo(Problem.INVALID_RESULT);
		assertThat(count("notifications")).isZero();
		var rejected = mapper.row(owner, row.id());
		reminders.retry(owner, row.id(), UUID.randomUUID(), new VersionInput(rejected.version()));
		complete(mapper.row(owner, row.id()));
		scans.scan();
		assertThat(count("notifications")).isEqualTo(1);
		assertThat(count("reminder_runs")).isEqualTo(3);
		assertThat(jobMapper.steps(owner, row.jobId()).getFirst().attempt()).isEqualTo(3);
	}

	@Test void pagingReadStateAndCrossOwnerDenialsPreserveTheFirstReadTimeAndOriginalSnapshots() {
		var rows = new ArrayList<Row>();
		for (int n = 0; n < 3; n++) {
			var round = n == 0 ? interview : interview(owner, application);
			booking(round, jobMapper.now().plusSeconds(1800 + n * 7200));
			var setting = reminders.save(owner, application, round, new SettingsInput(List.of(1440), 0L));
			reminders.advance(owner, setting.reminders().getFirst().id());
			rows.add(mapper.row(owner, setting.reminders().getFirst().id()));
		}
		for (var row : rows) { complete(row); reminders.advance(owner, row.id()); }
		var timestamp = jobMapper.now();
		db.update("UPDATE notifications SET created_at=? WHERE owner_id=?", java.sql.Timestamp.from(timestamp), owner.toString());
		db.update("UPDATE interview_reminders SET generated_at=? WHERE owner_id=? AND state='GENERATED'", java.sql.Timestamp.from(timestamp), owner.toString());
		var expected = notices().stream().map(notice -> notice.id().toString()).sorted(Comparator.reverseOrder()).toList();
		var first = notifications.list(owner, false, null, 1);
		var second = notifications.list(owner, false, first.nextCursor(), 1);
		var third = notifications.list(owner, false, second.nextCursor(), 1);
		assertThat(List.of(first.items().getFirst().id().toString(), second.items().getFirst().id().toString(), third.items().getFirst().id().toString())).isEqualTo(expected);
		assertThat(third.nextCursor()).isNull();
		var id = first.items().getFirst().id();
		var read = notifications.read(owner, id);
		assertThat(read.readAt()).isNotNull();
		assertThat(notifications.read(owner, id).readAt()).isEqualTo(read.readAt());
		assertThat(notifications.unread(owner).unreadCount()).isEqualTo(2);
		assertThat(notifications.list(owner, true, null, 20).items()).hasSize(2).noneMatch(notice -> notice.id().equals(id));
		var foreign = user();
		assertThat(notifications.list(foreign, false, null, 20).items()).isEmpty();
		assertThat(notifications.unread(foreign).unreadCount()).isZero();
		assertCode(() -> notifications.read(foreign, id), "NOT_FOUND");
		assertCode(() -> reminders.retry(foreign, rows.getFirst().id(), UUID.randomUUID(), new VersionInput(0L)), "NOT_FOUND");
		assertThat(notifications.unread(owner).unreadCount()).isEqualTo(2);
	}

	private View pending() {
		booking(interview, jobMapper.now().plusSeconds(1800));
		return save(List.of(60), 0).reminders().getFirst();
	}
	private Row queued() {
		var row = pending();
		assertThat(reminders.advance(owner, row.id())).isTrue();
		return mapper.row(owner, row.id());
	}
	private SettingsView save(List<Integer> minutes, long version) { return reminders.save(owner, application, interview, new SettingsInput(minutes, version)); }
	private List<Notice> notices() { return notifications.list(owner, false, null, 20).items(); }
	private JobModels.Envelope event(Row row) { return jobMapper.envelope(jobs.get(owner, row.jobId()).dispatches().getLast().id()); }
	private void complete(Row row) { assertThat(worker().process(event(row)).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED); }
	private JobWorker worker() { return new JobWorker(jobs, Map.of(ReminderRules.STEP, reminders::prepare), UUID.randomUUID(), json); }
	private JobWorker delayed(CountDownLatch ready, CountDownLatch release) {
		return new JobWorker(jobs, Map.of(ReminderRules.STEP, lease -> {
			var result = reminders.prepare(lease); ready.countDown(); await(release); return result;
		}), UUID.randomUUID(), json);
	}
	private CalendarModels.Event booking(UUID round, Instant start) {
		var id = calendar.createEvent(owner, UUID.randomUUID(), input(round, start)).id();
		return calendar.event(owner, id);
	}
	private CalendarModels.EventInput input(UUID round, Instant start) {
		return new CalendarModels.EventInput("Synthetic interview", CalendarModels.Kind.INTERVIEW, start.atOffset(ZoneOffset.UTC),
			start.plusSeconds(1800).atOffset(ZoneOffset.UTC), "UTC", application, round, null, null, null);
	}
	private void dueRetry(UUID job) {
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", job.toString());
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", job.toString());
	}
	private long count(String table) { return db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=?", Long.class, owner.toString()); }
	private UUID user() {
		var id = UUID.randomUUID();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic reminder fixture','UTC',UTC_TIMESTAMP(6))",
			id.toString(), "reminder-it-" + id.toString().replace("-", ""), "!not-an-authenticating-hash");
		owners.add(id); return id;
	}
	private UUID application(UUID user) {
		var id = UUID.randomUUID();
		db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Synthetic','Fixture','INTERVIEWING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", id.toString(), user.toString());
		return id;
	}
	private UUID interview(UUID user, UUID applicationId) {
		var id = UUID.randomUUID();
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Synthetic round','PLANNED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", id.toString(), user.toString(), applicationId.toString());
		return id;
	}
	private static void assertCode(Runnable action, String code) {
		assertThatThrownBy(action::run).isInstanceOf(AppException.class).extracting(error -> ((AppException) error).code()).isEqualTo(code);
	}
	private static void await(CountDownLatch latch) {
		try { assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue(); }
		catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
	}
	private static <T> List<T> concurrent(Callable<T> first, Callable<T> second) throws Exception {
		var start = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var a = pool.submit(() -> { start.await(); return first.call(); });
			var b = pool.submit(() -> { start.await(); return second.call(); });
			start.countDown(); return List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
		}
	}
}
