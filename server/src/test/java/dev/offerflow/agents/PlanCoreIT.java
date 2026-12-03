package dev.offerflow.agents;

import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.applications.ApplicationModels;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.evidence.EvidenceModels;
import dev.offerflow.plans.PlanModels;
import dev.offerflow.plans.PlanModels.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false"})
@ActiveProfiles("integration")
@Import(PlanHttpFixture.class)
class PlanCoreIT extends PlanIntegrationSupport {
	@Test void draftsEditsRejectionAndForgedApprovalNeverWriteFormalResourcesAndEveryRouteIsProtected() throws Exception {
		var seed = seed(false);
		noFormalWrites();
		var plan = seed.plan();
		assertThat(plan.canConfirm()).isFalse();
		assertThat(plan.assessments().getFirst().issues()).extracting(Issue::code).contains("MISSING_AVAILABILITY", "NO_AVAILABLE_SLOT");
		var before = formal();
		assertThat(error(alice.write("/api/plans/" + plan.id() + "/confirmations", new Confirm(plan.binding()), UUID.randomUUID()), 409))
			.isEqualTo("PLAN_NOT_SCHEDULABLE");
		status(bob.get("/api/plans/" + plan.id()), 404);
		status(bob.get("/api/analyses/" + seed.analysis().id() + "/plans"), 404);
		status(bob.get("/api/assets/" + seed.sample().asset().id() + "/plan-impact"), 404);
		status(bob.write("/api/plans", createRequest(seed.analysis()), UUID.randomUUID()), 404);
		status(bob.write("/api/plans/" + plan.id() + "/reject", new Revision(plan.revision()), null), 404);
		var unknown = (ObjectNode) json.valueToTree(createRequest(seed.analysis()));
		unknown.put("approved", true);
		status(alice.write("/api/plans", unknown, UUID.randomUUID()), 400);
		unknown.remove("approved"); unknown.put("owner_id", bob.id.toString());
		status(alice.write("/api/plans", unknown, UUID.randomUUID()), 400);
		status(alice.send("POST", "/api/plans", json.writeValueAsBytes(createRequest(seed.analysis())),
			Map.of("Content-Type", "application/json", "Idempotency-Key", UUID.randomUUID().toString(), "X-CSRF-TOKEN", "invalid")), 403);
		status(alice.send("GET", "/api/plans/" + plan.id(), null, Map.of("X-Expected-User", bob.id.toString())), 401);
		try (var anonymous = HttpClient.newHttpClient()) {
			assertThat(anonymous.send(HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/plans/" + plan.id())).build(),
				HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
		}
		var edited = edit(plan, plan.items());
		assertThat(edited.revision()).isEqualTo(plan.revision() + 1);
		var rejected = decode(alice.write("/api/plans/" + edited.id() + "/reject", new Revision(edited.revision()), null), 200, PlanModels.View.class);
		assertThat(rejected.state()).isEqualTo(State.REJECTED);
		assertThat(formal()).isEqualTo(before);
		assertThat(json.readTree(alice.get("/api/analyses/" + seed.analysis().id() + "/plans").body()).get("items").size()).isEqualTo(1);
		assertThat(recovery.slots(alice.id).slots()).isEmpty();
		record("plan-draft-auth-and-no-side-effects", Map.of("draft", plan, "rejected", rejected, "formal_before_after", before,
			"boundary", "Explicit Java stub and synthetic source receipt; not a model-quality or storage test"));
	}

	@ParameterizedTest @ValueSource(strings = {"owner", "revision", "input-id", "input-hash", "source", "calendar", "digest", "expiry", "consumed"})
	void eachConfirmationBindingIsRejectedIndependentlyOverProtectedHttp(String condition) throws Exception {
		var plan = withReminders(seed(true).plan());
		var confirmation = approve(plan);
		var before = formal();
		var binding = confirmation.binding();
		var submitted = new Binding(condition.equals("revision") ? binding.planRevision() + 1 : binding.planRevision(),
			condition.equals("input-id") ? UUID.randomUUID() : binding.inputId(),
			condition.equals("input-hash") ? "d".repeat(64) : binding.inputSha256(),
			condition.equals("source") ? "e".repeat(64) : binding.sourcesSha256(),
			condition.equals("calendar") ? binding.calendarRevision() + 1 : binding.calendarRevision(),
			condition.equals("digest") ? "f".repeat(64) : binding.actionsSha256());
		if (condition.equals("expiry")) {
			db.update("UPDATE plan_confirmations SET created_at=UTC_TIMESTAMP(6)-INTERVAL 601 SECOND,expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=?",
				confirmation.id().toString());
		}
		if (condition.equals("consumed")) {
			oneFormalGroup(decode(submitPlan(alice, plan.id(), new Submit(confirmation.id(), binding), UUID.randomUUID()), 200, SubmissionView.class));
			before = formal();
		}
		var storedPlan = planMapper.row(alice.id, plan.id());
		var response = submitPlan(condition.equals("owner") ? bob : alice, plan.id(), new Submit(confirmation.id(), submitted), UUID.randomUUID());
		var expected = switch (condition) {
			case "owner" -> "NOT_FOUND";
			case "revision" -> "PLAN_REVISION_CONFLICT";
			case "input-id", "input-hash" -> "PLAN_INPUT_CHANGED";
			case "source" -> "PLAN_SOURCE_CHANGED";
			case "calendar" -> "CALENDAR_REVISION_CONFLICT";
			case "digest" -> "PLAN_ACTIONS_CHANGED";
			case "expiry" -> "CONFIRMATION_EXPIRED";
			case "consumed" -> "CONFIRMATION_CONSUMED";
			default -> throw new IllegalArgumentException(condition);
		};
		assertThat(error(response, condition.equals("owner") ? 404 : 409)).isEqualTo(expected);
		assertThat(formal()).isEqualTo(before);
		assertThat(planMapper.row(alice.id, plan.id())).isEqualTo(storedPlan);
		record("plan-binding-" + condition, Map.of("expected_code", expected, "actual_response", json.readTree(response.body()), "unchanged_formal", before));
	}

	@ParameterizedTest @ValueSource(strings = {"plan", "evidence", "materials", "calendar", "deleted"})
	void actualEditsAndTombstonesMakeOldServerConfirmationsUnusable(String change) throws Exception {
		var seed = seed(true);
		var plan = withReminders(seed.plan());
		var confirmation = approve(plan);
		if (change.equals("plan")) edit(plan, plan.items());
		if (change.equals("evidence")) status(alice.write("/api/evidence/" + seed.sample().document().items().getFirst().id() + "/revisions",
			new EvidenceModels.Edit(1L, "Synthetic corrected source", false, "Synthetic correction"), UUID.randomUUID()), 201);
		if (change.equals("materials")) {
			var app = applications.detail(alice.id, alice.application);
			applications.addMaterials(alice.id, alice.application, new ApplicationModels.AddMaterials(app.version(), "New synthetic JD", "New synthetic resume"));
		}
		if (change.equals("calendar")) window();
		if (change.equals("deleted")) status(alice.write("/api/assets/" + seed.sample().asset().id() + "/delete",
			new AssetModels.VersionInput(seed.sample().asset().version()), UUID.randomUUID()), 200);
		assertThat(decode(alice.get("/api/plans/" + plan.id() + "/confirmations/" + confirmation.id()),
			200, ConfirmationView.class).state()).isEqualTo(ConfirmationState.INVALIDATED);
		var before = formal();
		var storedPlan = planMapper.row(alice.id, plan.id());
		var response = submitPlan(alice, plan.id(), new Submit(confirmation.id(), confirmation.binding()), UUID.randomUUID());
		var expected = change.equals("plan") ? "CONFIRMATION_INVALIDATED" : change.equals("calendar") ? "CALENDAR_REVISION_CONFLICT"
			: change.equals("deleted") ? "PLAN_SOURCE_UNAVAILABLE" : "PLAN_SOURCE_CHANGED";
		assertThat(error(response, 409)).isEqualTo(expected);
		assertThat(formal()).isEqualTo(before);
		assertThat(planMapper.row(alice.id, plan.id())).isEqualTo(storedPlan);
		assertThat(planMapper.confirmation(alice.id, plan.id(), confirmation.id()).consumedAt()).isNull();
		record("plan-actual-change-" + change, Map.of("response", json.readTree(response.body()), "unchanged_formal", before));
	}

	@Test void completedReplayIgnoresLaterCalendarVersionsButDifferentContentAndDifferentOwnersCannotReuseIt() throws Exception {
		var plan = withReminders(seed(true).plan());
		var confirmation = approve(plan);
		var request = new Submit(confirmation.id(), confirmation.binding());
		var key = UUID.randomUUID();
		var result = decode(submitPlan(alice, plan.id(), request, key), 200, SubmissionView.class);
		oneFormalGroup(result);
		window();
		assertThat(calendar.settings(alice.id).revision()).isGreaterThan(result.result().calendarRevision());
		var before = formal();
		assertThat(decode(submitPlan(alice, plan.id(), request, key), 200, SubmissionView.class)).isEqualTo(result);
		assertThat(decode(alice.get(result.resultUrl()), 200, SubmissionView.class)).isEqualTo(result);
		assertThat(error(submitPlan(alice, plan.id(), new Submit(UUID.randomUUID(), confirmation.binding()), key), 409)).isEqualTo("IDEMPOTENCY_CONFLICT");
		status(bob.get(result.resultUrl()), 404);
		status(bob.get("/api/plans/" + plan.id() + "/confirmations/" + confirmation.id()), 404);
		var forged = (ObjectNode) json.valueToTree(request); forged.put("approved", true);
		status(alice.write("/api/plans/" + plan.id() + "/submissions", forged, UUID.randomUUID()), 400);
		assertThat(formal()).isEqualTo(before);
		record("plan-completed-replay", Map.of("original", result, "advanced_calendar", calendar.settings(alice.id), "formal_unchanged", before));
	}

	@ParameterizedTest @ValueSource(strings = {"reminder", "final-result"})
	void realMysqlFailureRollsBackResourcesConsumptionAndRevisionThenSameKeyRetryCreatesOnlyOneGroup(String failurePoint) throws Exception {
		var plan = withReminders(seed(true).plan());
		var first = plan.items().getFirst();
		var second = new Item(UUID.randomUUID(), "Second synthetic task", first.notes(), first.reason(), first.recommendationIndex(),
			first.durationMinutes(), first.deadlineAt(), new Slot(first.slot().endsAt(),
				first.slot().endsAt().plusMinutes(first.durationMinutes()), first.slot().timeZone()), first.reminderMinutes());
		plan = edit(plan, List.of(first, second));
		var confirmation = approve(plan);
		var request = new Submit(confirmation.id(), confirmation.binding());
		var key = UUID.randomUUID();
		var before = formal();
		var constraint = "ck_t18_failure_" + UUID.randomUUID().toString().replace("-", "");
		var table = failurePoint.equals("reminder") ? "interview_reminders" : "plan_submissions";
		var check = "owner_id != '" + alice.id + "'" + (failurePoint.equals("reminder") ? "" : " OR state != 'COMPLETED'");
		db.execute("ALTER TABLE " + table + " ADD CONSTRAINT " + constraint + " CHECK (" + check + ")");
		HttpResponse<byte[]> failed;
		try { failed = submitPlan(alice, plan.id(), request, key); status(failed, 500); }
		finally { db.execute("ALTER TABLE " + table + " DROP CHECK " + constraint); }
		assertThat(formal()).isEqualTo(before);
		assertThat(planMapper.confirmation(alice.id, plan.id(), confirmation.id()).consumedAt()).isNull();
		assertThat(planMapper.row(alice.id, plan.id()).state()).isEqualTo(State.DRAFT);
		var submission = db.queryForObject("SELECT id FROM plan_submissions WHERE owner_id=? AND confirmation_id=?", String.class,
			alice.id.toString(), confirmation.id().toString());
		var storedFailure = decode(alice.get("/api/plan-submissions/" + submission), 200, SubmissionView.class);
		assertThat(storedFailure.state()).isEqualTo(SubmissionState.FAILED);
		assertThat(storedFailure.problem()).isEqualTo("SUBMISSION_FAILED");
		var result = decode(submitPlan(alice, plan.id(), request, key), 200, SubmissionView.class);
		assertThat(result.id().toString()).isEqualTo(submission);
		formalGroups(result, 2);
		assertThat(count("plan_resources", alice.id)).isEqualTo(2);
		record("plan-real-rollback-" + failurePoint, Map.of("injected_http_failure", json.readTree(failed.body()),
			"rolled_back_formal", before, "stored_failure", storedFailure, "successful_same_key_retry", result));
	}

	@Test void anActionFromAHistoricalInputCannotBeUsedAsCurrentCandidateProvenance() throws Exception {
		calendar.updateSettings(alice.id, new dev.offerflow.calendar.CalendarModels.SettingsInput("UTC", 0L)); window();
		var asset = ready(alice, 1);
		var first = agents.create(alice.id, UUID.randomUUID(), new AgentModels.Create(alice.application, alice.interview,
			input(alice, List.of(new AgentModels.Selection(asset.id(), null, true))), AgentModels.Scenario.SUCCESS, true));
		var waiting = execute(first);
		var old = waiting.actions().getFirst().id();
		var document = importEvidence(alice, asset);
		var resumed = agents.resume(alice.id, waiting.id(), UUID.randomUUID(), new AgentModels.Resume(waiting.version(),
			input(alice, List.of(new AgentModels.Selection(asset.id(), document.revision().id(), true))), true));
		var done = execute(resumed);
		var request = new Create(done.id(), done.version(), done.input().id(), old, calendar.settings(alice.id).revision(), true);
		assertThat(error(alice.write("/api/plans", request, UUID.randomUUID()), 409)).isEqualTo("PLAN_PROPOSAL_OUTDATED");
		assertThat(count("plan_drafts", alice.id)).isZero();
		noFormalWrites();
		record("plan-historical-action-rejected", Map.of("old_input", waiting.input().id(), "current_input", done.input().id(), "historical_action", old));
	}
}
