package dev.offerflow.agents;

import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import dev.offerflow.applications.ApplicationModels;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.calendar.CalendarModels;
import dev.offerflow.evidence.EvidenceModels;
import dev.offerflow.plans.*;
import dev.offerflow.plans.PlanModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false"})
@ActiveProfiles("integration")
@Import(PlanHttpFixture.class)
class PlanConcurrencyIT extends PlanIntegrationSupport {
	@MockitoSpyBean PlanMapper writes;
	@MockitoSpyBean PlanService validation;

	@ParameterizedTest @ValueSource(booleans = {false, true})
	void processingReplayReturnsPromptlyEvenWhenAnExpiredExecutorStillOwnsItsRow(boolean expireLease) throws Exception {
		var seed = seed(true);
		var plan = withReminders(seed.plan());
		var confirmation = approve(plan);
		var request = new Submit(confirmation.id(), confirmation.binding());
		var key = UUID.randomUUID();
		var sourceHeld = new CountDownLatch(1);
		var releaseSource = new CountDownLatch(1);
		var executionEntered = new CountDownLatch(1);
		var execute = new CountDownLatch(1);
		var once = new AtomicBoolean();
		var delegate = mockingDetails(writes).getMockCreationSettings().getDefaultAnswer();
		doAnswer(call -> {
			if (once.compareAndSet(false, true)) { executionEntered.countDown(); await(execute); }
			return delegate.answer(call);
		}).when(writes).lockSubmission(any(), any());
		try (var pool = Executors.newFixedThreadPool(2)) {
			var holder = pool.submit(() -> tx().executeWithoutResult(status -> {
				assetMapper.lock(alice.id, seed.sample().asset().id());
				sourceHeld.countDown(); await(releaseSource);
			}));
			await(sourceHeld);
			var original = pool.submit(() -> submitPlan(alice, plan.id(), request, key));
			try {
				await(executionEntered);
				if (expireLease) db.update("""
					UPDATE plan_submissions SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND
					WHERE owner_id=? AND confirmation_id=?
					""", alice.id.toString(), confirmation.id().toString());
				execute.countDown();
				var waiters = waitForSql("FROM assets", seed.sample().asset().id(), 1);
				var replay = decode(submitPlan(alice, plan.id(), request, key), 202, SubmissionView.class);
				assertThat(replay.state()).isEqualTo(SubmissionState.PROCESSING);
				assertThat(replay.result()).isNull();
				assertThat(error(submitPlan(alice, plan.id(), new Submit(UUID.randomUUID(), request.binding()), key), 409))
					.isEqualTo("IDEMPOTENCY_CONFLICT");
				noFormalWrites();
				assertThat(count("plan_submissions", alice.id)).isEqualTo(1);
				releaseSource.countDown();
				holder.get(10, TimeUnit.SECONDS);
				var completed = decode(original.get(10, TimeUnit.SECONDS), 200, SubmissionView.class);
				oneFormalGroup(completed);
				assertThat(completed.id()).isEqualTo(replay.id());
				assertThat(completed.resultUrl()).isEqualTo(replay.resultUrl());
				assertThat(decode(submitPlan(alice, plan.id(), request, key), 200, SubmissionView.class)).isEqualTo(completed);
				record("plan-processing-" + expireLease, Map.of("expired_lease_fixture", expireLease, "real_asset_waiters", waiters,
					"processing_replay", replay, "completed", completed, "pool_maximum", connections.getMaximumPoolSize()));
			} finally { execute.countDown(); releaseSource.countDown(); }
		}
	}

	@Test void twoIndependentKeysConsumeTheSameConfirmationOnlyOnce() throws Exception {
		var plan = withReminders(seed(true).plan());
		var confirmation = approve(plan);
		var request = new Submit(confirmation.id(), confirmation.binding());
		var replies = concurrently(() -> submitPlan(alice, plan.id(), request, UUID.randomUUID()),
			() -> submitPlan(alice, plan.id(), request, UUID.randomUUID()));
		assertThat(replies).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 409);
		var success = decode(replies.stream().filter(reply -> reply.statusCode() == 200).findFirst().orElseThrow(), 200, SubmissionView.class);
		assertThat(error(replies.stream().filter(reply -> reply.statusCode() == 409).findFirst().orElseThrow(), 409))
			.isEqualTo("CONFIRMATION_CONSUMED");
		oneFormalGroup(success);
		assertThat(count("plan_submissions", alice.id)).isEqualTo(2);
		record("plan-two-key-consumption", Map.of("responses", replies.stream().map(reply -> json.readTree(reply.body())).toList(),
			"formal", formal(), "confirmation", planMapper.confirmation(alice.id, plan.id(), confirmation.id())));
	}

	@Test void anExpiredAdmissionCanBeTakenOverAndItsDelayedOriginalExecutorIsFencedOut() throws Exception {
		var plan = withReminders(seed(true).plan());
		var confirmation = approve(plan);
		var request = new Submit(confirmation.id(), confirmation.binding());
		var key = UUID.randomUUID();
		var admitted = new CountDownLatch(1);
		var resumeOriginal = new CountDownLatch(1);
		var once = new AtomicBoolean();
		var delegate = mockingDetails(writes).getMockCreationSettings().getDefaultAnswer();
		doAnswer(call -> {
			if (once.compareAndSet(false, true)) { admitted.countDown(); await(resumeOriginal); }
			return delegate.answer(call);
		}).when(writes).lockSubmission(any(), any());
		try (var pool = Executors.newSingleThreadExecutor()) {
			var original = pool.submit(() -> submitPlan(alice, plan.id(), request, key));
			try {
				await(admitted);
				var before = db.queryForMap("SELECT id,attempt_token FROM plan_submissions WHERE owner_id=? AND confirmation_id=?",
					alice.id.toString(), confirmation.id().toString());
				db.update("UPDATE plan_submissions SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=?", before.get("id"));
				var recovered = decode(submitPlan(alice, plan.id(), request, key), 200, SubmissionView.class);
				assertThat(recovered.id().toString()).isEqualTo(before.get("id"));
				assertThat(planMapper.submission(alice.id, recovered.id()).attemptToken().toString()).isNotEqualTo(before.get("attempt_token"));
				resumeOriginal.countDown();
				assertThat(decode(original.get(10, TimeUnit.SECONDS), 200, SubmissionView.class)).isEqualTo(recovered);
				oneFormalGroup(recovered);
				assertThat(count("plan_submissions", alice.id)).isEqualTo(1);
				record("plan-expired-admission-takeover", Map.of("completed", recovered, "rotated_attempt_fence", true,
					"delayed_original_cannot_duplicate", true,
					"fixture", "A bounded gate before the execution row lock plus an expired durable admission lease; no process-kill or wall-clock crash claim"));
			} finally { resumeOriginal.countDown(); }
		}
	}

	@ParameterizedTest @ValueSource(booleans = {false, true})
	void manualCalendarMoveAndConfirmationSerializeWithoutRebasing(boolean confirmationFirst) throws Exception {
		var initial = withReminders(seed(true).plan());
		var manual = calendar.createEvent(alice.id, UUID.randomUUID(),
			eventInput("Independent manual event", start.plusSeconds(10800), start.plusSeconds(14400), null, "Independent notes"));
		var plan = edit(initial, initial.items());
		var confirmation = approve(plan);
		var request = new Submit(confirmation.id(), confirmation.binding());
		var slot = plan.items().getFirst().slot();
		var move = new CalendarModels.EditEvent(
			eventInput("Independent moved event", slot.startsAt().toInstant(), slot.endsAt().toInstant(), null, "Independent notes"), 0L);
		var held = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var waiters = new AtomicReference<List<Long>>();
		HttpResponse<byte[]> submissionReply;
		try (var pool = Executors.newFixedThreadPool(2)) {
			if (confirmationFirst) {
				gateValidation(held, release);
				var submission = pool.submit(() -> submitPlan(alice, plan.id(), request, UUID.randomUUID()));
				await(held);
				var edit = pool.submit(() -> write(alice, "PUT", "/api/calendar/events/" + manual.id(), move));
				try { waiters.set(waitForSql("calendar_state", alice.id, 1)); }
				finally { release.countDown(); }
				submissionReply = submission.get(10, TimeUnit.SECONDS);
				status(submissionReply, 200);
				assertThat(error(edit.get(10, TimeUnit.SECONDS), 409)).isEqualTo("CALENDAR_CONFLICT");
				assertThat(calendar.event(alice.id, manual.id()).version()).isZero();
				assertThat(count("calendar_events", alice.id)).isEqualTo(2);
				assertThat(count("learning_tasks", alice.id)).isEqualTo(1);
			} else {
				var edit = pool.submit(() -> tx().execute(status -> {
					var result = calendar.editEvent(alice.id, manual.id(), move);
					held.countDown(); await(release); return result;
				}));
				await(held);
				var submission = pool.submit(() -> submitPlan(alice, plan.id(), request, UUID.randomUUID()));
				try { waiters.set(waitForSql("calendar_state", alice.id, 1)); }
				finally { release.countDown(); }
				assertThat(edit.get(10, TimeUnit.SECONDS).version()).isEqualTo(1);
				submissionReply = submission.get(10, TimeUnit.SECONDS);
				assertThat(error(submissionReply, 409)).isEqualTo("CALENDAR_REVISION_CONFLICT");
				assertThat(count("calendar_events", alice.id)).isEqualTo(1);
				assertThat(count("learning_tasks", alice.id)).isZero();
				assertThat(count("interview_reminders", alice.id)).isZero();
				assertThat(planMapper.confirmation(alice.id, plan.id(), confirmation.id()).consumedAt()).isNull();
			}
		} finally { release.countDown(); }
		record("plan-calendar-race-" + confirmationFirst, Map.of("confirmation_first", confirmationFirst,
			"calendar_waiters", waiters.get(), "submission", json.readTree(submissionReply.body()), "formal", formal()));
	}

	@ParameterizedTest @ValueSource(strings = {"evidence", "materials"})
	void sourceEditsAlreadyHoldingTheirLockInvalidateTheWaitingSubmission(String source) throws Exception {
		var seed = seed(true);
		var plan = withReminders(seed.plan());
		var confirmation = approve(plan);
		var before = formal();
		var held = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var waiters = new AtomicReference<List<Long>>();
		try (var pool = Executors.newFixedThreadPool(2)) {
			var edit = pool.submit(() -> tx().executeWithoutResult(status -> {
				if (source.equals("evidence")) evidence.edit(alice.id, seed.sample().document().items().getFirst().id(), UUID.randomUUID(),
					new EvidenceModels.Edit(1L, "New synthetic evidence", false, "User correction"));
				else {
					var app = applications.detail(alice.id, alice.application);
					applications.addMaterials(alice.id, alice.application,
						new ApplicationModels.AddMaterials(app.version(), "Revised synthetic JD", "Revised synthetic resume"));
				}
				held.countDown(); await(release);
			}));
			await(held);
			var submission = pool.submit(() -> submitPlan(alice, plan.id(), new Submit(confirmation.id(), confirmation.binding()), UUID.randomUUID()));
			try {
				waiters.set(waitForSql(source.equals("evidence") ? "FROM assets" : "FROM applications",
					source.equals("evidence") ? seed.sample().asset().id() : alice.application, 1));
			} finally { release.countDown(); }
			edit.get(10, TimeUnit.SECONDS);
			var response = submission.get(10, TimeUnit.SECONDS);
			assertThat(error(response, 409)).isEqualTo("PLAN_SOURCE_CHANGED");
			assertThat(formal()).isEqualTo(before);
			assertThat(planMapper.confirmation(alice.id, plan.id(), confirmation.id()).consumedAt()).isNull();
			record("plan-source-race-" + source, Map.of("database_waiters", waiters.get(),
				"submission", json.readTree(response.body()), "unchanged_formal", before));
		} finally { release.countDown(); }
	}

	@ParameterizedTest @ValueSource(booleans = {false, true})
	void deletionAndMultiSourceConfirmationHaveACompleteWinnerWithoutDeletingTheOtherSource(boolean confirmationFirst) throws Exception {
		calendar.updateSettings(alice.id, new CalendarModels.SettingsInput("UTC", 0L)); window();
		var selected = List.of(sample(alice), sample(alice)).stream()
			.sorted(Comparator.comparing(sample -> sample.asset().id().toString())).toList();
		var retained = selected.getFirst();
		var removed = selected.getLast();
		var analysis = execute(agents.create(alice.id, UUID.randomUUID(), new AgentModels.Create(alice.application, alice.interview,
			input(alice, selected.stream().map(sample -> new AgentModels.Selection(sample.asset().id(), sample.document().revision().id(), true)).toList()),
			AgentModels.Scenario.SUCCESS, true)));
		assertThat(analysis.state()).isEqualTo(AgentModels.State.COMPLETED);
		var plan = withReminders(decode(alice.write("/api/plans", createRequest(analysis), UUID.randomUUID()), 201, PlanModels.View.class));
		var confirmation = approve(plan);
		var request = new Submit(confirmation.id(), confirmation.binding());
		var key = UUID.randomUUID();
		var budgets = ledger();
		var held = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var waiters = new AtomicReference<List<Long>>();
		HttpResponse<byte[]> submissionReply;
		try (var pool = Executors.newFixedThreadPool(2)) {
			if (confirmationFirst) {
				gateValidation(held, release);
				var submission = pool.submit(() -> submitPlan(alice, plan.id(), request, key));
				await(held);
				var deletion = pool.submit(() -> alice.write("/api/assets/" + removed.asset().id() + "/delete",
					new AssetModels.VersionInput(removed.asset().version()), UUID.randomUUID()));
				try { waiters.set(waitForSql("FROM assets", removed.asset().id(), 1)); }
				finally { release.countDown(); }
				submissionReply = submission.get(10, TimeUnit.SECONDS);
				var result = decode(submissionReply, 200, SubmissionView.class);
				status(deletion.get(10, TimeUnit.SECONDS), 200);
				assertThat(count("plan_resources", alice.id)).isEqualTo(1);
				var resource = result.result().resources().getFirst();
				assertThat(learning.task(alice.id, resource.taskId()).title()).isEqualTo("Source removed");
				assertThat(calendar.event(alice.id, resource.eventId()).notes()).isNull();
				assertThat(calendar.settings(alice.id).revision()).isEqualTo(result.result().calendarRevision() + 1);
				assertThat(decode(submitPlan(alice, plan.id(), request, key), 200, SubmissionView.class)).isEqualTo(result);
			} else {
				var deletion = pool.submit(() -> tx().execute(status -> {
					var result = assets.delete(alice.id, removed.asset().id(), UUID.randomUUID(), new AssetModels.VersionInput(removed.asset().version()));
					held.countDown(); await(release); return result;
				}));
				await(held);
				var submission = pool.submit(() -> submitPlan(alice, plan.id(), request, key));
				try { waiters.set(waitForSql("INSERT INTO plan_submissions", confirmation.id(), 1)); }
				finally { release.countDown(); }
				deletion.get(10, TimeUnit.SECONDS);
				submissionReply = submission.get(10, TimeUnit.SECONDS);
				assertThat(error(submissionReply, 409)).isEqualTo("PLAN_SOURCE_UNAVAILABLE");
				noFormalWrites();
				assertThat(count("plan_resources", alice.id)).isZero();
				assertThat(planMapper.confirmation(alice.id, plan.id(), confirmation.id()).consumedAt()).isNull();
			}
		} finally { release.countDown(); }
		assertThat(planMapper.row(alice.id, plan.id()).state()).isEqualTo(State.SOURCE_UNAVAILABLE);
		assertThat(assets.get(alice.id, retained.asset().id())).isEqualTo(retained.asset());
		assertThat(evidence.revision(alice.id, retained.asset().id(), retained.document().revision().id())).isEqualTo(retained.document());
		assertThat(ledger()).isEqualTo(budgets);
		status(alice.get("/api/plans/" + plan.id()), 404);
		record("plan-deletion-race-" + confirmationFirst, Map.of("confirmation_first", confirmationFirst,
			"source_waiters", waiters.get(), "submission", json.readTree(submissionReply.body()), "formal", formal(),
			"other_source_retained", retained.asset().id(), "usage_unchanged", true));
	}

	private void gateValidation(CountDownLatch entered, CountDownLatch release) {
		var once = new AtomicBoolean();
		doAnswer(call -> {
			if (once.compareAndSet(false, true)) { entered.countDown(); await(release); }
			return call.callRealMethod();
		}).when(AopTestUtils.<PlanService>getUltimateTargetObject(validation)).validateCurrent(any(), any());
	}
}
