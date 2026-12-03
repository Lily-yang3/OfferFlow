package dev.offerflow.agents;

import java.net.http.HttpResponse;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import com.zaxxer.hikari.HikariDataSource;
import dev.offerflow.assets.*;
import dev.offerflow.calendar.*;
import dev.offerflow.learning.*;
import dev.offerflow.jobs.*;
import dev.offerflow.plans.*;
import dev.offerflow.plans.PlanModels.*;
import dev.offerflow.reminders.*;
import static org.assertj.core.api.Assertions.*;

abstract class PlanIntegrationSupport extends AgentIntegrationSupport {
	@Autowired PlanService plans;
	@Autowired PlanMapper planMapper;
	@Autowired PlanCleanup planCleanup;
	@Autowired PlanSubmissionService submissions;
	@Autowired CalendarService calendar;
	@Autowired LearningService learning;
	@Autowired ReminderService reminders;
	@Autowired ReminderMapper reminderMapper;
	@Autowired NotificationService notifications;
	@Autowired HikariDataSource connections;
	Instant start, end;

	@BeforeEach void planClockAndPool() {
		start = jobMapper.now().plusSeconds(1200).truncatedTo(ChronoUnit.SECONDS);
		end = start.plusSeconds(86400);
		assertThat(connections.getMaximumPoolSize()).isEqualTo(8);
		assertThat(connections.getConnectionTimeout()).isEqualTo(5000);
	}

	@Override AgentModels.InputRequest input(Client client, List<AgentModels.Selection> selected) {
		var before = super.input(client, selected);
		return new AgentModels.InputRequest(before.goal(), before.applicationVersion(), before.interviewVersion(),
			before.materialRevision(), selected, true, true, start, end);
	}
	record Seed(Sample sample, AgentModels.View analysis, PlanModels.View plan) {}
	Seed seed(boolean windows) throws Exception {
		calendar.updateSettings(alice.id, new CalendarModels.SettingsInput("UTC", calendar.settings(alice.id).revision()));
		if (windows) window();
		var sample = sample(alice);
		var analysis = execute(submit(sample, AgentModels.Scenario.SUCCESS));
		assertThat(analysis.state()).isEqualTo(AgentModels.State.COMPLETED);
		var request = createRequest(analysis);
		return new Seed(sample, analysis, decode(alice.write("/api/plans", request, UUID.randomUUID()), 201, PlanModels.View.class));
	}
	Create createRequest(AgentModels.View analysis) {
		return new Create(analysis.id(), analysis.version(), analysis.input().id(),
			analysis.actions().stream().filter(action -> action.name().equals("propose_slots")).findFirst().orElseThrow().id(),
			calendar.settings(alice.id).revision(), true);
	}
	void window() {
		calendar.createWindow(alice.id, UUID.randomUUID(), new CalendarModels.WindowInput("Explicit synthetic window",
			start.atOffset(ZoneOffset.UTC), end.atOffset(ZoneOffset.UTC), "UTC"));
	}
	PlanModels.View withReminders(PlanModels.View plan) throws Exception {
		var before = plan.items().getFirst();
		var item = new Item(before.id(), before.title(), "Synthetic generated private notes", before.reason(), before.recommendationIndex(),
			before.durationMinutes(), before.deadlineAt(), before.slot(), List.of(60));
		return edit(plan, List.of(item));
	}
	PlanModels.View edit(PlanModels.View plan, List<Item> items) throws Exception {
		return decode(write(alice, "PUT", "/api/plans/" + plan.id(),
			new Edit(plan.revision(), calendar.settings(alice.id).revision(), items)), 200, PlanModels.View.class);
	}
	ConfirmationView approve(PlanModels.View plan) throws Exception {
		return decode(alice.write("/api/plans/" + plan.id() + "/confirmations", new Confirm(plan.binding()), UUID.randomUUID()),
			201, ConfirmationView.class);
	}
	HttpResponse<byte[]> submitPlan(Client client, UUID plan, Submit request, UUID key) throws Exception {
		return client.write("/api/plans/" + plan + "/submissions", request, key);
	}
	SubmissionView commitPlan(PlanModels.View plan) throws Exception {
		var confirmation = approve(plan);
		return decode(submitPlan(alice, plan.id(), new Submit(confirmation.id(), confirmation.binding()), UUID.randomUUID()), 200, SubmissionView.class);
	}
	HttpResponse<byte[]> write(Client client, String method, String path, Object body) throws Exception {
		return client.send(method, path, json.writeValueAsBytes(body), Map.of("Content-Type", "application/json",
			"X-CSRF-TOKEN", client.csrf(), "X-Expected-User", client.id.toString()));
	}
	<T> T decode(HttpResponse<byte[]> response, int status, Class<T> type) {
		status(response, status); return json.readValue(response.body(), type);
	}
	String error(HttpResponse<byte[]> response, int status) {
		status(response, status); return json.readTree(response.body()).get("code").asString();
	}
	CalendarModels.EventInput eventInput(String title, Instant from, Instant to, UUID task, String notes) {
		return new CalendarModels.EventInput(title, task == null ? CalendarModels.Kind.OTHER : CalendarModels.Kind.PREPARATION,
			from.atOffset(ZoneOffset.UTC), to.atOffset(ZoneOffset.UTC), "UTC", task == null ? null : alice.application,
			null, task == null ? null : end.atOffset(ZoneOffset.UTC), notes, task);
	}
	Map<String, Object> formal() {
		return Map.of("tasks", count("learning_tasks", alice.id), "events", count("calendar_events", alice.id),
			"reminders", count("interview_reminders", alice.id), "notifications", count("notifications", alice.id),
			"completions", count("learning_task_completions", alice.id), "calendar_revision", calendar.settings(alice.id).revision());
	}
	void oneFormalGroup(SubmissionView result) {
		formalGroups(result, 1);
	}
	void formalGroups(SubmissionView result, int size) {
		assertThat(result.state()).isEqualTo(SubmissionState.COMPLETED);
		assertThat(result.result().resources()).hasSize(size);
		for (var resource : result.result().resources()) {
			assertThat(learning.task(alice.id, resource.taskId()).status()).isEqualTo(LearningModels.TaskStatus.PENDING);
			assertThat(calendar.event(alice.id, resource.eventId()).learningTaskId()).isEqualTo(resource.taskId());
			assertThat(resource.reminderIds()).hasSize(1);
			assertThat(reminderMapper.row(alice.id, resource.reminderIds().getFirst()).state()).isEqualTo(ReminderModels.State.PENDING);
		}
		assertThat(count("learning_tasks", alice.id)).isEqualTo(size);
		assertThat(count("calendar_events", alice.id)).isEqualTo(size);
		assertThat(count("interview_reminders", alice.id)).isEqualTo(size);
		assertThat(count("learning_task_completions", alice.id)).isZero();
		assertThat(count("notifications", alice.id)).isZero();
	}
	JobModels.Lease fixtureOriginalBarrier(AssetModels.View deleting) {
		var original = jobs.claim(jobMapper.envelope(deleting.cleanup().dispatches().getFirst().id()), UUID.randomUUID()).lease();
		assertThat(jobs.complete(original, json.writeValueAsString(
			new AssetModels.Cleanup(deleting.id(), UploadPolicy.CLEANUP_STRATEGY, 0L, true)))).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var job = jobs.get(alice.id, deleting.cleanup().id());
		var step = job.steps().stream().filter(item -> item.name().equals(AssetService.PURGE_STEP)).findFirst().orElseThrow();
		var dispatch = job.dispatches().stream().filter(item -> item.stepId().equals(step.id())).findFirst().orElseThrow();
		return jobs.claim(jobMapper.envelope(dispatch.id()), UUID.randomUUID()).lease();
	}
	void prepareReminder(UUID reminder) {
		assertThat(reminders.advance(alice.id, reminder)).isTrue();
		var row = reminderMapper.row(alice.id, reminder);
		var job = jobs.get(alice.id, row.jobId());
		var event = jobMapper.envelope(job.dispatches().getFirst().id());
		var worker = new JobWorker(jobs, Map.of("reminder.prepare", reminders::prepare), UUID.randomUUID(), json);
		assertThat(worker.process(event).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
	}
	Map<String, Object> ledger() {
		var result = new LinkedHashMap<String, Object>();
		for (var table : List.of("usage_reservations", "usage_budgets", "usage_execution_slots", "usage_slot_recoveries")) {
			result.put(table, db.queryForList("SELECT * FROM " + table + " WHERE owner_id=?"
				+ (table.equals("usage_budgets") ? " OR owner_id IS NULL" : "") + " ORDER BY 1", alice.id.toString()));
		}
		return result;
	}
	static void await(CountDownLatch latch) {
		try { assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue(); }
		catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
	}
	void waitForSubmission(UUID confirmation) throws InterruptedException {
		var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
		while (System.nanoTime() < deadline) {
			if (db.queryForObject("SELECT COUNT(*) FROM plan_submissions WHERE owner_id=? AND confirmation_id=?", Integer.class,
					alice.id.toString(), confirmation.toString()) == 1) return;
			Thread.sleep(10);
		}
		fail("Submission admission did not commit while the source lock was held");
	}
	List<Long> waitForSql(String sql, UUID identity, int size) throws InterruptedException {
		var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
		List<Long> waiters = List.of();
		while (System.nanoTime() < deadline) {
			waiters = db.queryForList("""
				SELECT ID FROM information_schema.processlist WHERE DB=DATABASE() AND COMMAND='Query'
					AND ID<>CONNECTION_ID() AND INFO LIKE ? AND INFO LIKE ?
				""", Long.class, "%" + sql + "%", "%" + identity + "%");
			if (waiters.size() == size) return waiters;
			Thread.sleep(10);
		}
		throw new AssertionError("Expected " + size + " SQL waiters for " + sql + " but saw " + waiters);
	}
	TransactionTemplate tx() { return new TransactionTemplate(transactions); }
}
