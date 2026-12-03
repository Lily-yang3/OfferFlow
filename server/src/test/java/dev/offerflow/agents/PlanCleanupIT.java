package dev.offerflow.agents;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.ActiveProfiles;
import dev.offerflow.applications.ApplicationModels;
import dev.offerflow.assets.*;
import dev.offerflow.calendar.CalendarModels;
import dev.offerflow.jobs.*;
import dev.offerflow.learning.LearningModels;
import dev.offerflow.plans.PlanModels;
import dev.offerflow.plans.PlanModels.*;
import dev.offerflow.reminders.ReminderModels;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false"})
@ActiveProfiles("integration")
@Import(PlanHttpFixture.class)
class PlanCleanupIT extends PlanIntegrationSupport {
	@Test void hashesScrubOnlyGeneratedFieldsAndOldVersionsCannotRestoreThem() throws Exception {
		var seed = seed(true);
		var initial = withReminders(seed.plan());
		var first = initial.items().getFirst();
		var second = new Item(UUID.randomUUID(), "Second generated task", "Second generated notes", first.reason(), first.recommendationIndex(),
			first.durationMinutes(), first.deadlineAt(), new Slot(first.slot().endsAt(),
				first.slot().endsAt().plusMinutes(first.durationMinutes()), "UTC"), List.of(60));
		var independentTask = learning.createTask(alice.id, UUID.randomUUID(),
			new LearningModels.TaskInput(first.title(), first.notes(), alice.application, null));
		var independentEvent = calendar.createEvent(alice.id, UUID.randomUUID(),
			eventInput(first.title(), start.plusSeconds(10800), start.plusSeconds(14400), null, first.notes()));
		var manualTask = learning.task(alice.id, independentTask.id());
		var manualEvent = calendar.event(alice.id, independentEvent.id());
		var plan = edit(initial, List.of(first, second));
		var confirmation = approve(plan);
		var command = new Submit(confirmation.id(), confirmation.binding());
		var key = UUID.randomUUID();
		var result = decode(submitPlan(alice, plan.id(), command, key), 200, SubmissionView.class);
		var a = result.result().resources().getFirst();
		var b = result.result().resources().getLast();
		decode(write(alice, "PUT", "/api/learning/tasks/" + a.taskId(),
			new LearningModels.EditTask(first.title(), "Independent user task note", 0L)), 200, LearningModels.Task.class);
		var editedEventInput = eventInput("Independent user event title", first.slot().startsAt().toInstant(),
			first.slot().endsAt().toInstant(), a.taskId(), first.notes());
		var editedEvent = decode(write(alice, "PUT", "/api/calendar/events/" + a.eventId(),
			new CalendarModels.EditEvent(editedEventInput, 0L)), 200, CalendarModels.Event.class);
		var currentReminder = reminderMapper.schedule(alice.id, a.eventId(), editedEvent.version()).getFirst().id();
		prepareReminder(currentReminder); assertThat(reminders.advance(alice.id, currentReminder)).isTrue();
		prepareReminder(b.reminderIds().getFirst()); assertThat(reminders.advance(alice.id, b.reminderIds().getFirst())).isTrue();
		var notices = notifications.list(alice.id, false, null, 20).items();
		assertThat(notices).hasSize(2).allSatisfy(notice -> {
			assertThat(notice.interviewId()).isNull();
			assertThat(notice.roundName()).isEqualTo("Preparation");
		});
		var editedNotice = notices.stream().filter(notice -> notice.eventId().equals(a.eventId())).findFirst().orElseThrow();
		var read = decode(alice.write("/api/notifications/" + editedNotice.id() + "/read", Map.of(), null), 200, ReminderModels.Notice.class);
		var completedTask = decode(write(alice, "PATCH", "/api/learning/tasks/" + a.taskId() + "/status",
			new LearningModels.ChangeTaskStatus(LearningModels.TaskStatus.COMPLETED, 1L, 37, "User-recorded completion fact")),
			200, LearningModels.Task.class);
		var facts = learning.completions(alice.id, a.taskId(), null, 20);
		var before = impact(seed.sample().asset().id());
		assertThat(before.plans()).isEqualTo(1);
		assertThat(before.tasks()).isEqualTo(2);
		assertThat(before.editedTasksRetained()).isEqualTo(1);
		assertThat(before.editedEventsRetained()).isEqualTo(1);
		assertThat(before.editedNotificationsRetained()).isEqualTo(1);
		assertThat(before.completionFactsRetained()).isEqualTo(1);
		var revision = calendar.settings(alice.id).revision();
		var deleting = delete(seed.sample().asset());
		assertThat(calendar.settings(alice.id).revision()).isEqualTo(revision + 1);
		var cleanedTask = learning.task(alice.id, a.taskId());
		var cleanedEvent = calendar.event(alice.id, a.eventId());
		assertThat(cleanedTask.title()).isEqualTo("Source removed");
		assertThat(cleanedTask.notes()).isEqualTo("Independent user task note");
		assertThat(cleanedTask.status()).isEqualTo(LearningModels.TaskStatus.COMPLETED);
		assertThat(cleanedTask.version()).isEqualTo(completedTask.version() + 1);
		assertThat(cleanedEvent.title()).isEqualTo(editedEvent.title());
		assertThat(cleanedEvent.notes()).isNull();
		assertThat(cleanedEvent.version()).isEqualTo(editedEvent.version() + 1);
		assertThat(learning.task(alice.id, b.taskId()).title()).isEqualTo("Source removed");
		assertThat(learning.task(alice.id, b.taskId()).notes()).isNull();
		assertThat(calendar.event(alice.id, b.eventId()).title()).isEqualTo("Source removed");
		assertThat(calendar.event(alice.id, b.eventId()).notes()).isNull();
		assertThat(learning.completions(alice.id, a.taskId(), null, 20)).isEqualTo(facts);
		assertThat(learning.task(alice.id, independentTask.id())).isEqualTo(manualTask);
		assertThat(calendar.event(alice.id, independentEvent.id())).isEqualTo(manualEvent);
		assertThat(error(write(alice, "PUT", "/api/learning/tasks/" + a.taskId(),
			new LearningModels.EditTask(first.title(), first.notes(), completedTask.version())), 409)).isEqualTo("VERSION_CONFLICT");
		assertThat(error(write(alice, "PUT", "/api/calendar/events/" + a.eventId(),
			new CalendarModels.EditEvent(editedEventInput, editedEvent.version())), 409)).isEqualTo("VERSION_CONFLICT");
		var afterNotices = notifications.list(alice.id, false, null, 20).items();
		assertThat(afterNotices.stream().filter(notice -> notice.id().equals(read.id())).findFirst().orElseThrow().readAt()).isEqualTo(read.readAt());
		assertThat(afterNotices).extracting(ReminderModels.Notice::eventTitle).containsExactlyInAnyOrder("Source removed", "Independent user event title");
		var atTombstone = impact(seed.sample().asset().id());
		assertThat(atTombstone.tombstoned()).isTrue();
		assertThat(atTombstone.planBodiesPurged()).isFalse();
		assertThat(atTombstone.affectedDataDomains()).containsExactly("plans", "learning_tasks", "calendar", "reminders", "notifications");
		assertThat(atTombstone.retentionPolicy()).contains("Retained edits may still refer to the source");
		status(alice.get("/api/plans/" + plan.id()), 404);
		assertThat(planMapper.row(alice.id, plan.id()).bodyJson()).isNotNull();
		var later = decode(write(alice, "PUT", "/api/learning/tasks/" + a.taskId(),
			new LearningModels.EditTask(cleanedTask.title(), "User note authored after deletion", cleanedTask.version())), 200, LearningModels.Task.class);
		purge(deleting);
		assertThat(learning.task(alice.id, a.taskId())).isEqualTo(later);
		assertThat(calendar.settings(alice.id).revision()).isEqualTo(revision + 1);
		assertThat(planMapper.row(alice.id, plan.id()).bodyJson()).isNull();
		assertThat(planMapper.row(alice.id, plan.id()).sourcesJson()).isNull();
		assertThat(impact(seed.sample().asset().id()).planBodiesPurged()).isTrue();
		assertThat(decode(submitPlan(alice, plan.id(), command, key), 200, SubmissionView.class)).isEqualTo(result);
		status(alice.get("/api/notifications"), 200);
		record("plan-selective-purge-and-old-version-fences", Map.of("before", before, "at_tombstone", atTombstone,
			"after_purge", impact(seed.sample().asset().id()), "retained_completion", facts,
			"notices", afterNotices, "calendar_revision_increment", 1, "independent_manual_rows_unchanged", true));
	}

	@ParameterizedTest @ValueSource(strings = {"tombstone", "body-purge"})
	void realDatabaseFailureRollsBackTheWholeCleanupPhase(String phase) throws Exception {
		var seed = seed(true);
		var plan = withReminders(seed.plan());
		var result = commitPlan(plan);
		var reminder = result.result().resources().getFirst().reminderIds().getFirst();
		prepareReminder(reminder); assertThat(reminders.advance(alice.id, reminder)).isTrue();
		var constraint = "ck_t18_cleanup_" + UUID.randomUUID().toString().replace("-", "");
		var table = phase.equals("tombstone") ? "plan_resources" : "plan_drafts";
		var check = phase.equals("tombstone") ? "redacted_at IS NULL" : "body_json IS NOT NULL";
		var key = UUID.randomUUID();
		AssetModels.View deleting = phase.equals("tombstone") ? null : delete(seed.sample().asset());
		var lease = deleting == null ? null : fixtureOriginalBarrier(deleting);
		var before = cleanupRows();
		db.execute("ALTER TABLE " + table + " ADD CONSTRAINT " + constraint + " CHECK (" + check + ")");
		try {
			if (lease == null) status(alice.write("/api/assets/" + seed.sample().asset().id() + "/delete",
				new AssetModels.VersionInput(seed.sample().asset().version()), key), 500);
			else assertThatExceptionOfType(DataAccessException.class).isThrownBy(() -> assets.purgeDerived(lease));
		} finally { db.execute("ALTER TABLE " + table + " DROP CHECK " + constraint); }
		assertThat(cleanupRows()).isEqualTo(before);
		if (lease == null) {
			assertThat(assets.get(alice.id, seed.sample().asset().id()).deleteRequestedAt()).isNull();
			deleting = decode(alice.write("/api/assets/" + seed.sample().asset().id() + "/delete",
				new AssetModels.VersionInput(seed.sample().asset().version()), key), 200, AssetModels.View.class);
			purge(deleting);
		} else {
			assertThat(planMapper.row(alice.id, plan.id()).bodyJson()).isNotNull();
			assertThat(jobs.complete(lease, json.writeValueAsString(assets.purgeDerived(lease)))).isEqualTo(JobModels.FinishStatus.COMMITTED);
		}
		assertThat(assets.get(alice.id, seed.sample().asset().id()).state()).isEqualTo(AssetModels.State.DELETED);
		assertThat(planMapper.row(alice.id, plan.id()).bodyJson()).isNull();
		record("plan-cleanup-rollback-" + phase, Map.of("checked_tables", before.keySet(),
			"actual_mysql_check_failure", true, "whole_phase_rolled_back", true, "retry_purged_plan", plan.id()));
	}

	@ParameterizedTest @ValueSource(strings = {"projection-commit", "projection-rollback", "deletion-first"})
	void reminderProjectionAndDeletionWaitOnTheSameCalendarFenceWithoutRestoringPrivateTitles(String order) throws Exception {
		var seed = seed(true);
		var result = commitPlan(withReminders(seed.plan()));
		var reminder = result.result().resources().getFirst().reminderIds().getFirst();
		prepareReminder(reminder);
		var held = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var waiting = new AtomicReference<List<Long>>();
		try (var pool = Executors.newFixedThreadPool(2)) {
			if (order.equals("deletion-first")) {
				var deletion = pool.submit(() -> tx().execute(status -> {
					var value = assets.delete(alice.id, seed.sample().asset().id(), UUID.randomUUID(),
						new AssetModels.VersionInput(seed.sample().asset().version()));
					held.countDown(); await(release); return value;
				}));
				await(held);
				var projection = pool.submit(() -> reminders.advance(alice.id, reminder));
				try { waiting.set(waitForSql("calendar_state", alice.id, 1)); }
				finally { release.countDown(); }
				deletion.get(10, TimeUnit.SECONDS);
				assertThat(projection.get(10, TimeUnit.SECONDS)).isFalse();
			} else {
				var projection = pool.submit(() -> tx().executeWithoutResult(status -> {
					assertThat(reminders.advance(alice.id, reminder)).isTrue();
					assertThat(count("notifications", alice.id)).isEqualTo(1);
					held.countDown(); await(release);
					if (order.equals("projection-rollback")) status.setRollbackOnly();
				}));
				await(held);
				var deletion = pool.submit(() -> delete(seed.sample().asset()));
				try { waiting.set(waitForSql("calendar_state", alice.id, 1)); }
				finally { release.countDown(); }
				projection.get(10, TimeUnit.SECONDS);
				deletion.get(10, TimeUnit.SECONDS);
			}
		} finally { release.countDown(); }
		assertThat(reminders.advance(alice.id, reminder)).isFalse();
		var notices = notifications.list(alice.id, false, null, 20).items();
		assertThat(notices).hasSize(order.equals("projection-commit") ? 1 : 0);
		assertThat(notices).allSatisfy(notice -> assertThat(notice.eventTitle()).isEqualTo("Source removed"));
		assertThat(connections.getHikariPoolMXBean().getThreadsAwaitingConnection()).isZero();
		record("plan-notification-delete-" + order, Map.of("order", order, "actual_calendar_waiters", waiting.get(),
			"notices", notices, "reminder", reminderMapper.row(alice.id, reminder)));
	}

	@Test void aLateReminderWorkerProofCannotRecreateANotificationAfterDeletion() throws Exception {
		var seed = seed(true);
		var result = commitPlan(withReminders(seed.plan()));
		var reminder = result.result().resources().getFirst().reminderIds().getFirst();
		assertThat(reminders.advance(alice.id, reminder)).isTrue();
		var job = jobs.get(alice.id, reminderMapper.row(alice.id, reminder).jobId());
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var worker = new JobWorker(jobs, Map.of("reminder.prepare", lease -> {
			var proof = reminders.prepare(lease); entered.countDown(); await(release); return proof;
		}), UUID.randomUUID(), json);
		try (var pool = Executors.newSingleThreadExecutor()) {
			var running = pool.submit(() -> worker.process(jobMapper.envelope(job.dispatches().getFirst().id())));
			try {
				await(entered);
				purge(delete(seed.sample().asset()));
				assertThat(running.isDone()).isFalse();
			} finally { release.countDown(); }
			assertThat(running.get(10, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		}
		assertThat(reminders.advance(alice.id, reminder)).isFalse();
		assertThat(count("notifications", alice.id)).isZero();
		assertThat(reminderMapper.row(alice.id, reminder).state()).isEqualTo(ReminderModels.State.SUPERSEDED);
		record("plan-late-reminder-proof", Map.of("worker_proof_committed", true, "private_notification_count", 0,
			"eligibility", reminderMapper.row(alice.id, reminder).state(), "proof_contains_resource_ids_only", true));
	}

	@Test void cleanupRetainsUnknownUsageAndThePhysicalSlotUntilTheInFlightCallActuallyReturns() throws Exception {
		var seed = seed(true);
		commitPlan(withReminders(seed.plan()));
		var unknown = execute(submit(seed.sample(), AgentModels.Scenario.TIMEOUT_UNKNOWN));
		assertThat(unknown.usage().unknownMicros()).isEqualTo(1_000_000);
		var queued = submit(seed.sample(), AgentModels.Scenario.SUCCESS);
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var blocked = withModel(context -> {
			entered.countDown(); await(release);
			return new AgentModels.ModelResponse(null, null);
		});
		try (var pool = Executors.newSingleThreadExecutor()) {
			var running = pool.submit(() -> worker(blocked).process(event(queued)));
			try {
				await(entered);
				assertThat(usageMapper.heldSlots(alice.id)).isEqualTo(1);
				var before = ledger();
				purge(delete(seed.sample().asset()));
				assertThat(ledger()).isEqualTo(before);
				assertThat(usageMapper.heldSlots(alice.id)).isEqualTo(1);
				assertThat(running.isDone()).isFalse();
				assertThat(planMapper.derived(alice.id, seed.sample().asset().id())).hasSize(1);
			} finally { release.countDown(); }
			assertThat(running.get(10, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.STALE);
		}
		assertThat(usageMapper.heldSlots(alice.id)).isZero();
		assertThat(usage.agentSummary(alice.id, unknown.id()).unknownMicros()).isEqualTo(1_000_000);
		assertThat(usage.agentSummary(alice.id, queued.id()).unknownMicros()).isEqualTo(1_000_000);
		record("plan-cleanup-usage-fences", Map.of("prior_unknown_retained_micros", 1_000_000,
			"new_unknown_after_physical_return_micros", 1_000_000, "owner_and_global_ledgers_unchanged_during_purge", true,
			"slot_released_only_after_return", true, "model", "Barrier-controlled local Java stub, not a provider"));
	}

	@ParameterizedTest @ValueSource(booleans = {false, true})
	void manualEditsAndTombstoneRedactionSerializeAndRejectStaleBodies(boolean editFirst) throws Exception {
		var seed = seed(true);
		var plan = withReminders(seed.plan());
		var resource = commitPlan(plan).result().resources().getFirst();
		var item = plan.items().getFirst();
		var taskEdit = new LearningModels.EditTask("User task title", "User task notes", 0L);
		var eventEdit = new CalendarModels.EditEvent(eventInput("User event title", item.slot().startsAt().toInstant(),
			item.slot().endsAt().toInstant(), resource.taskId(), "User event notes"), 0L);
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var waiters = new AtomicReference<List<Long>>();
		try (var pool = Executors.newFixedThreadPool(3)) {
			if (editFirst) {
				var editing = pool.submit(() -> tx().executeWithoutResult(status -> {
					learning.editTask(alice.id, resource.taskId(), taskEdit);
					calendar.editEvent(alice.id, resource.eventId(), eventEdit);
					entered.countDown(); await(release);
				}));
				await(entered);
				var deleting = pool.submit(() -> delete(seed.sample().asset()));
				try { waiters.set(waitForSql("calendar_state", alice.id, 1)); }
				finally { release.countDown(); }
				editing.get(10, TimeUnit.SECONDS); deleting.get(10, TimeUnit.SECONDS);
				assertThat(learning.task(alice.id, resource.taskId()).notes()).isEqualTo("User task notes");
				assertThat(calendar.event(alice.id, resource.eventId()).notes()).isEqualTo("User event notes");
				assertThat(impact(seed.sample().asset().id()).editedTasksRetained()).isEqualTo(1);
				assertThat(impact(seed.sample().asset().id()).editedEventsRetained()).isEqualTo(1);
			} else {
				var deleting = pool.submit(() -> tx().executeWithoutResult(status -> {
					assets.delete(alice.id, seed.sample().asset().id(), UUID.randomUUID(), new AssetModels.VersionInput(seed.sample().asset().version()));
					entered.countDown(); await(release);
				}));
				await(entered);
				var task = pool.submit(() -> write(alice, "PUT", "/api/learning/tasks/" + resource.taskId(), taskEdit));
				var event = pool.submit(() -> write(alice, "PUT", "/api/calendar/events/" + resource.eventId(), eventEdit));
				try { waiters.set(waitForSql("calendar_state", alice.id, 2)); }
				finally { release.countDown(); }
				deleting.get(10, TimeUnit.SECONDS);
				assertThat(error(task.get(10, TimeUnit.SECONDS), 409)).isEqualTo("VERSION_CONFLICT");
				assertThat(error(event.get(10, TimeUnit.SECONDS), 409)).isEqualTo("VERSION_CONFLICT");
				assertThat(learning.task(alice.id, resource.taskId()).title()).isEqualTo("Source removed");
				assertThat(calendar.event(alice.id, resource.eventId()).title()).isEqualTo("Source removed");
			}
		} finally { release.countDown(); }
		record("plan-manual-edit-delete-" + editFirst, Map.of("edit_first", editFirst, "calendar_waiters", waiters.get(),
			"task", learning.task(alice.id, resource.taskId()), "event", calendar.event(alice.id, resource.eventId())));
	}

	@Test void ordinaryInterviewRemindersAndNoticesRemainIndependentOfPreparationCleanup() throws Exception {
		var seed = seed(true);
		var preparation = commitPlan(withReminders(seed.plan())).result().resources().getFirst();
		prepareReminder(preparation.reminderIds().getFirst());
		assertThat(reminders.advance(alice.id, preparation.reminderIds().getFirst())).isTrue();
		var round = applications.addInterview(alice.id, alice.application,
			new ApplicationModels.InterviewInput("Independent planned round", ApplicationModels.InterviewStatus.PLANNED, null,
				applications.detail(alice.id, alice.application).version()));
		var at = start.plusSeconds(10800).atOffset(java.time.ZoneOffset.UTC);
		var event = calendar.createEvent(alice.id, UUID.randomUUID(), new CalendarModels.EventInput("Independent interview",
			CalendarModels.Kind.INTERVIEW, at, at.plusHours(1), "UTC", alice.application, round.id(), null, "Manual round notes", null));
		var settings = reminders.save(alice.id, alice.application, round.id(), new ReminderModels.SettingsInput(List.of(1440), 0L));
		var reminder = settings.reminders().getFirst().id();
		prepareReminder(reminder); assertThat(reminders.advance(alice.id, reminder)).isTrue();
		var notice = notifications.list(alice.id, false, null, 20).items().stream().filter(item -> round.id().equals(item.interviewId())).findFirst().orElseThrow();
		assertThat(notice.roundName()).isEqualTo("Independent planned round");
		var moved = new CalendarModels.EventInput("Independent revised interview", CalendarModels.Kind.INTERVIEW,
			at.plusHours(1), at.plusHours(2), "UTC", alice.application, round.id(), null, "Manual round notes", null);
		calendar.editEvent(alice.id, event.id(), new CalendarModels.EditEvent(moved, 0L));
		reminders.save(alice.id, alice.application, round.id(), new ReminderModels.SettingsInput(List.of(), settings.version()));
		assertThat(reminderMapper.schedule(alice.id, event.id(), 1)).singleElement()
			.satisfies(row -> assertThat(row.state()).isEqualTo(ReminderModels.State.DISABLED));
		var before = notifications.list(alice.id, false, null, 20).items().stream().filter(item -> item.id().equals(notice.id())).findFirst().orElseThrow();
		assertThat(before.context()).isEqualTo(ReminderModels.Context.UPDATED);
		purge(delete(seed.sample().asset()));
		var after = notifications.list(alice.id, false, null, 20).items();
		assertThat(after).contains(before);
		assertThat(after.stream().filter(item -> item.eventId().equals(preparation.eventId())).findFirst().orElseThrow().eventTitle())
			.isEqualTo("Source removed");
		record("plan-interview-reminder-compatibility", Map.of("interview_notice_retained", before, "all_notices", after,
			"new_interview_reminder_disabled", reminderMapper.schedule(alice.id, event.id(), 1)));
	}

	private AssetModels.View delete(AssetModels.View asset) throws Exception {
		return decode(alice.write("/api/assets/" + asset.id() + "/delete", new AssetModels.VersionInput(asset.version()), UUID.randomUUID()),
			200, AssetModels.View.class);
	}
	private void purge(AssetModels.View deleting) {
		var lease = fixtureOriginalBarrier(deleting);
		assertThat(jobs.complete(lease, json.writeValueAsString(assets.purgeDerived(lease)))).isEqualTo(JobModels.FinishStatus.COMMITTED);
	}
	private DeletionImpact impact(UUID asset) throws Exception {
		return decode(alice.get("/api/assets/" + asset + "/plan-impact"), 200, DeletionImpact.class);
	}
	private Map<String, List<String>> cleanupRows() {
		var result = new LinkedHashMap<String, List<String>>();
		for (var table : List.of("plan_drafts", "plan_confirmations", "plan_submissions", "plan_resources", "learning_tasks",
				"learning_task_completions", "calendar_events", "interview_reminders", "reminder_runs", "notifications", "calendar_state",
				"assets", "asset_runs", "processing_jobs", "job_steps", "job_input_snapshots", "outbox_events", "idempotency_records",
				"agent_runs", "agent_actions", "agent_inputs", "agent_sources", "agent_executions")) {
			result.put(table, db.queryForList("SELECT * FROM " + table + " WHERE owner_id=?", alice.id.toString()).stream()
				.map(json::writeValueAsString).sorted().toList());
		}
		return result;
	}
}
