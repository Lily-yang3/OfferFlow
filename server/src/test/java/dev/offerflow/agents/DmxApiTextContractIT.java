package dev.offerflow.agents;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.*;
import dev.offerflow.plans.PlanModels;
import dev.offerflow.providers.*;
import dev.offerflow.recovery.RecoveryJournal;
import static dev.offerflow.providers.OpenAiFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** EXTERNAL admission with a test-only loopback transport; no supplier, real credentials or model-quality claim. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false",
	"spring.datasource.username=${OFFERFLOW_DB_USER}"})
@ActiveProfiles("integration")
@Import(DmxApiTextContractIT.Protocol.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DmxApiTextContractIT extends AgentIntegrationSupport {
	@TestConfiguration(proxyBeanMethods = false)
	static class Protocol {
		@Bean(destroyMethod = "close") OpenAiFixture protocolFixture() throws Exception { return new OpenAiFixture(); }
		@Bean @Primary DmxApiSettings textSettings(OpenAiFixture fixture) { return fixture.externalDmxSettings(); }
		@Bean(destroyMethod = "close") @Primary DmxApiClient textClient(OpenAiFixture fixture, DmxApiSettings settings) {
			return fixture.externalDmxClient(settings);
		}
	}
	@Autowired OpenAiFixture stub;
	@Autowired DmxApiSettings settings;
	@Autowired CalendarService calendar;
	@MockitoSpyBean RecoveryJournal journal;

	@BeforeEach void ownedContractBoundary() {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class))
			.isEqualTo("offerflow_agent_core_" + Objects.requireNonNull(System.getenv("OFFERFLOW_PROTOCOL_NONCE")));
		assertThat(settings.mode()).isEqualTo(OpenAiSettings.Mode.EXTERNAL);
		assertThat(stub.endpoint().getHost()).isEqualTo("127.0.0.1");
		stub.reset();
	}

	@Override @AfterEach void cleanOwnedRows() {
		super.cleanOwnedRows();
		db.update("DELETE FROM usage_budgets WHERE owner_id IS NULL AND budget_key LIKE 'dmxapi:global:%'");
		stub.assertHealthy();
	}

	@ParameterizedTest @ValueSource(booleans = {false, true})
	void textContractReachesACitedDraftAndUnknownChargesSurviveCheckpointReplay(boolean repair) throws Exception {
		var capability = alice.get("/api/agents/capabilities");
		status(capability, 200);
		assertThat(json.readTree(capability.body()).path("dmxapi").path("enabled").booleanValue()).isTrue();
		assertThat(parsing.capabilities().dmxapi().enabled()).isFalse();
		var sample = sample(alice);
		var consent = settings.consent(DmxApiSettings.Channel.REVIEW, json);
		var request = request(sample, consent);
		status(alice.write("/api/analyses", request(sample, stub.dmxSettings().consent(DmxApiSettings.Channel.REVIEW, json)), UUID.randomUUID()), 409);
		assertThat(count("agent_runs", alice.id)).isZero();
		replies(sample, repair);
		var expectedCalls = repair ? 6 : 5;
		var key = UUID.randomUUID();
		var queued = parsed(alice.write("/api/analyses", request, key), 202);
		worker(lease -> {
			handler.execute(lease);
			throw new JobWorker.WorkFailure(JobModels.Failure.TRANSIENT_FAILURE);
		}).process(event(queued));
		var retained = mapper.actions(alice.id, queued.id());
		var before = agents.get(alice.id, queued.id());
		assertThat(before.state()).isEqualTo(State.RETRY_WAIT);
		assertThat(before.usage().calls()).isEqualTo(expectedCalls);
		assertThat(before.usage().unknownMicros()).isEqualTo(expectedCalls * 300_000);
		due(queued.job().id());
		var done = execute(before);
		assertThat(done.state()).isEqualTo(State.COMPLETED);
		assertThat(done.simulated()).isFalse();
		assertThat(done.report().sources()).containsExactly(new Citation(sample.document().items().getFirst().id(), sample.document().revision().id()));
		assertThat(done.usage()).isEqualTo(before.usage());
		assertThat(done.usage().settledMicros()).isZero();
		assertThat(mapper.actions(alice.id, done.id())).isEqualTo(retained);
		var receipts = retained.stream().filter(action -> action.kind() == Kind.MODEL)
			.map(action -> usageMapper.row(alice.id, action.reservationId())).toList();
		assertThat(receipts).hasSize(expectedCalls).allSatisfy(receipt -> {
			assertThat(receipt.state()).isEqualTo(UsageModels.State.UNKNOWN);
			assertThat(receipt.reservedMicros()).isEqualTo(300_000);
			assertThat(receipt.settledMicros()).isNull();
			assertThat(receipt.actualUnits()).isNull();
			assertThat(receipt.problem()).isEqualTo(repair && receipt.id().equals(retained.getFirst().reservationId())
				? ParsingModels.Problem.INVALID_RESPONSE : ParsingModels.Problem.USAGE_UNAVAILABLE);
			usage.unknown(receipt, receipt.problem());
		});
		assertThat(parsed(alice.write("/api/analyses", request, key), 202)).isEqualTo(done);
		assertThat(parsed(alice.get("/api/analyses/" + done.id()), 200)).isEqualTo(done);
		var proposal = done.actions().stream().filter(action -> "propose_slots".equals(action.name())).findFirst().orElseThrow();
		var draftResponse = alice.write("/api/plans", new PlanModels.Create(done.id(), done.version(), done.input().id(),
			proposal.id(), calendar.settings(alice.id).revision(), null, true), UUID.randomUUID());
		status(draftResponse, 201);
		var draft = json.readValue(draftResponse.body(), PlanModels.View.class);
		assertThat(draft.analysisId()).isEqualTo(done.id());
		assertThat(draft.state()).isEqualTo(PlanModels.State.DRAFT);
		assertThat(stub.requests()).hasSize(expectedCalls).allSatisfy(sent -> {
			assertThat(sent.path()).isEqualTo("/v1/chat/completions");
			assertThat(sent.json().path("enable_thinking").booleanValue()).isFalse();
			assertThat(sent.json().path("enable_search").booleanValue()).isFalse();
			assertThat(sent.json().path("n").intValue()).isEqualTo(1);
			assertThat(sent.json().path("response_format").path("type").asString()).isEqualTo("json_object");
			assertThat(sent.json().has("tools")).isFalse();
		});
		assertThat(json.writeValueAsString(retained)).doesNotContain("UNVERIFIED_COST", "synthetic-external-contract-token", "\"cost\"", "REJECTED_BODY_SENTINEL");
		if (repair) {
			assertThat(retained.stream().filter(action -> action.state() == ActionState.REJECTED).toList()).singleElement()
				.satisfies(action -> {
					assertThat(action.summary()).contains("NULL_REQUIRED|$.missing_information|ARRAY");
					assertThat(action.responseJson()).isNull();
					assertThat(action.providerStateJson()).isNull();
				});
		}
		noFormalWrites();
		record(repair ? "text-contract-repaired-draft" : "text-contract-draft", Map.of("completed", done, "draft", draft, "reservations", receipts,
			"checkpoints", retained, "requests", stub.requests()));
	}

	@Test void unknownChargesStillConsumeTheSameEightCallAllowance() throws Exception {
		var sample = sample(alice);
		stub.respond(request -> qwenChat(json.writeValueAsString(
			new Decision(DecisionKind.CONTINUE, null, null, null, "Synthetic bounded continuation."))));
		var done = execute(parsed(alice.write("/api/analyses",
			request(sample, settings.consent(DmxApiSettings.Channel.REVIEW, json)), UUID.randomUUID()), 202));
		assertThat(done.state()).isEqualTo(State.FAILED);
		assertThat(done.problem()).isEqualTo(Problem.MODEL_LIMIT);
		assertThat(done.usage().calls()).isEqualTo(8);
		assertThat(done.usage().unknownMicros()).isEqualTo(2_400_000);
		assertThat(done.usage().remainingMicros()).isEqualTo(600_000);
		assertThat(done.usage().settledMicros()).isZero();
		assertThat(stub.requests()).hasSize(8);
		noFormalWrites();
		record("text-contract-call-limit", done);
	}

	@Test void emptySubstringLookupUsesSelectedSourcesAndContinuesFromStoredSearchReceipts() throws Exception {
		var selected = sample(alice);
		sample(alice);
		sample(bob);
		var literal = "selected fictional notes";
		assertThat(selected.document().items()).noneMatch(item -> !item.unrecognized()
			&& item.text().toLowerCase(Locale.ROOT).contains(literal));
		var turn = new AtomicInteger();
		stub.respond(request -> {
			var index = turn.getAndIncrement();
			var input = json.readTree(request.json().path("messages").get(1).path("content").asString());
			var searches = input.path("completed_actions").valueStream()
				.filter(action -> "TOOL".equals(action.path("kind").asString()) && "search_evidence".equals(action.path("name").asString()))
				.toList();
			assertThat(searches).hasSize(Math.min(index, 2));
			if (index > 0) {
				assertThat(searches.getFirst().path("arguments")).isEqualTo(json.valueToTree(Map.of("query", literal, "per_source", 1)));
				assertThat(searches.getFirst().path("result")).isEqualTo(json.valueToTree(new AgentTools.SearchResult(List.of(), 0, false)));
			}
			JsonNode hit = null;
			if (index >= 2) {
				var search = searches.get(1);
				assertThat(search.path("arguments")).isEqualTo(json.valueToTree(Map.of("query", "", "per_source", 1)));
				var items = search.path("result").path("items");
				assertThat(items).hasSize(1);
				hit = items.get(0);
				assertThat(hit.path("asset_id").asString()).isEqualTo(selected.asset().id().toString());
				assertThat(hit.path("revision_id").asString()).isEqualTo(selected.document().revision().id().toString());
				assertThat(hit.path("evidence_id").asString()).isNotEqualTo(hit.path("asset_id").asString());
				var parent = input.path("completed_actions").valueStream()
					.filter(action -> action.path("action_id").equals(search.path("parent_action_id"))).findFirst().orElseThrow();
				assertThat(parent.path("result").path("tools").get(search.path("tool_index").intValue()).path("arguments"))
					.isEqualTo(search.path("arguments"));
			}
			Decision decision;
			if (index == 0) {
				decision = new Decision(DecisionKind.TOOLS, List.of(
					new ToolRequest("get_case_context", json.createObjectNode()),
					new ToolRequest("search_evidence", json.valueToTree(Map.of("query", literal, "per_source", 1)))),
					null, null, "Synthetic context and literal lookup.");
			} else if (index == 1) {
				decision = new Decision(DecisionKind.TOOLS, List.of(new ToolRequest("search_evidence",
					json.valueToTree(Map.of("query", "", "per_source", 1)))), null, null, "Synthetic bounded selected-source browse.");
			} else if (index == 2) {
				decision = new Decision(DecisionKind.TOOLS, List.of(new ToolRequest("get_evidence_detail", json.valueToTree(Map.of(
					"evidence_id", hit.path("evidence_id").asString(), "revision_id", hit.path("revision_id").asString())))),
					null, null, "Synthetic use of the actual returned pair.");
			} else {
				assertThat(index).isEqualTo(3);
				var citations = List.of(new Citation(UUID.fromString(hit.path("evidence_id").asString()), UUID.fromString(hit.path("revision_id").asString())));
				var statement = new Statement("Synthetic fixture statement, not an actual model assessment.", citations);
				var limitations = input.path("limitations").valueStream().map(value -> value.asString()).toList();
				decision = new Decision(DecisionKind.REPORT, null, new Report(1, DmxApiSettings.REVIEW_VERSION, false,
					List.of(statement), List.of(statement), List.of(statement), limitations, citations), null, "Synthetic cited fixture report.");
			}
			return qwenChat(json.writeValueAsString(decision));
		});
		var done = execute(parsed(alice.write("/api/analyses",
			request(selected, settings.consent(DmxApiSettings.Channel.REVIEW, json)), UUID.randomUUID()), 202));
		assertThat(done.state()).isEqualTo(State.COMPLETED);
		assertThat(done.usage().calls()).isEqualTo(4);
		assertThat(done.usage().unknownMicros()).isEqualTo(1_200_000);
		assertThat(done.usage().settledMicros()).isZero();
		assertThat(done.report().sources()).singleElement()
			.satisfies(citation -> assertThat(citation.revisionId()).isEqualTo(selected.document().revision().id()));
		assertThat(stub.requests()).hasSize(4);
		noFormalWrites();
		record("text-contract-empty-search-continuation", Map.of(
			"completed", done, "checkpoints", mapper.actions(alice.id, done.id()), "requests", stub.requests()));
	}

	@Test void assetIdCannotReplaceAFragmentOrTriggerAnotherModelRequest() throws Exception {
		var sample = sample(alice);
		stub.respond(request -> qwenChat(json.writeValueAsString(new Decision(DecisionKind.TOOLS,
			List.of(new ToolRequest("get_evidence_detail", json.valueToTree(Map.of(
				"evidence_id", sample.asset().id(), "revision_id", sample.document().revision().id())))),
			null, null, "Synthetic incorrect asset-as-fragment request."))));
		var done = execute(parsed(alice.write("/api/analyses",
			request(sample, settings.consent(DmxApiSettings.Channel.REVIEW, json)), UUID.randomUUID()), 202));
		assertThat(done.state()).isEqualTo(State.FAILED);
		assertThat(done.problem()).isEqualTo(Problem.INVALID_CITATION);
		assertThat(done.report()).isNull();
		assertThat(done.canRetry()).isFalse();
		assertThat(done.canResume()).isFalse();
		assertThat(done.usage().calls()).isEqualTo(1);
		assertThat(done.usage().unknownMicros()).isEqualTo(300_000);
		assertThat(done.usage().settledMicros()).isZero();
		var actions = mapper.actions(alice.id, done.id());
		assertThat(actions).hasSize(2);
		assertThat(actions.get(0).state()).isEqualTo(ActionState.COMPLETED);
		assertThat(actions.get(1).state()).isEqualTo(ActionState.REJECTED);
		assertThat(actions.get(1).problem()).isEqualTo(Problem.INVALID_CITATION);
		assertThat(json.readTree(actions.get(1).requestJson()).path("evidence_id").asString()).isEqualTo(sample.asset().id().toString());
		assertThat(actions.get(1).responseJson()).isNull();
		assertThat(stub.requests()).hasSize(1);
		noFormalWrites();
		record("text-contract-asset-id-rejected", done);
	}

	@Test void restoredUsageStopsAnApprovedQueuedRunBeforeTransport() throws Exception {
		var sample = sample(alice);
		var queued = parsed(alice.write("/api/analyses",
			request(sample, settings.consent(DmxApiSettings.Channel.REVIEW, json)), UUID.randomUUID()), 202);
		doReturn(true).when(journal).usageReconciliationRequired();
		assertThat(agents.capabilities().dmxapi().enabled()).isFalse();
		assertThat(agents.capabilities().dmxapi().policy()).isEqualTo(settings.consent(DmxApiSettings.Channel.REVIEW, json));
		assertThat(agents.capabilities().dmxapi().unavailableReason())
			.isEqualTo(DmxApiSettings.Unavailable.RECOVERY_USAGE_RECONCILIATION_REQUIRED);
		var done = execute(queued);
		assertThat(done.state()).isEqualTo(State.FAILED);
		assertThat(done.problem()).isEqualTo(Problem.PROVIDER_DISABLED);
		assertThat(done.usage().calls()).isZero();
		assertThat(stub.requests()).isEmpty();
		record("text-contract-recovery-fence", done);
	}

	@ParameterizedTest @ValueSource(strings = {"nonzero", "unknown"})
	void unsupportedUsageStopsOneRequestWithoutRefundingTheUnknownCharge(String problem) throws Exception {
		var sample = sample(alice);
		stub.respond(request -> {
			var response = (ObjectNode) body(qwenChat(json.writeValueAsString(
				new Decision(DecisionKind.CONTINUE, null, null, null, "Not an accepted action."))));
			((ObjectNode) response.path("usage")).put("nonzero".equals(problem) ? "input_tokens" : "unverified_tokens", 1);
			return Reply.json(response);
		});
		var done = execute(parsed(alice.write("/api/analyses",
			request(sample, settings.consent(DmxApiSettings.Channel.REVIEW, json)), UUID.randomUUID()), 202));
		assertThat(done.state()).isEqualTo(State.FAILED);
		assertThat(done.problem()).isEqualTo(Problem.INVALID_STRUCTURE);
		assertThat(done.usage().calls()).isEqualTo(1);
		assertThat(done.usage().unknownMicros()).isEqualTo(300_000);
		assertThat(done.usage().settledMicros()).isZero();
		assertThat(done.report()).isNull();
		assertThat(stub.requests()).hasSize(1);
		assertThat(json.writeValueAsString(mapper.actions(alice.id, done.id()))).doesNotContain("UNVERIFIED_COST", "synthetic-external-contract-token");
		noFormalWrites();
		record("text-contract-usage-" + problem, done);
	}

	private Create request(Sample sample, ProviderConsent consent) {
		return new Create(alice.application, alice.interview, input(alice,
			List.of(new Selection(sample.asset().id(), sample.document().revision().id(), true))),
			Scenario.SUCCESS, null, ProviderChoice.DMXAPI, true, consent);
	}

	private void replies(Sample sample, boolean repair) {
		var turn = new AtomicInteger();
		stub.respond(request -> {
			var index = turn.getAndIncrement();
			var input = json.readTree(request.json().path("messages").get(1).path("content").asString());
			if (repair && index == 0) {
				return qwenChat(json.writeValueAsString(new Decision(DecisionKind.TOOLS,
					List.of(new ToolRequest("get_case_context", json.createObjectNode())), null, List.of(), "REJECTED_BODY_SENTINEL")));
			}
			if (repair) {
				index--;
				assertThat(input.path("rejected_model_actions")).hasSize(1);
				assertThat(input.path("rejected_model_actions").get(0).path("diagnostic").path("code").asString()).isEqualTo("NULL_REQUIRED");
				assertThat(input.path("rejected_model_actions").get(0).path("diagnostic").path("field").asString()).isEqualTo("$.missing_information");
				assertThat(input.toString()).doesNotContain("REJECTED_BODY_SENTINEL", "UNVERIFIED_COST", "synthetic-external-contract-token");
			}
			var hit = index >= 2 ? input.path("completed_actions").valueStream()
				.filter(action -> "TOOL".equals(action.path("kind").asString()) && "search_evidence".equals(action.path("name").asString()))
				.findFirst().orElseThrow().path("result").path("items").get(0) : null;
			if (hit != null) {
				assertThat(hit.propertyNames()).containsExactlyInAnyOrder("evidence_id", "revision_id", "asset_id", "text", "simulated");
				assertThat(hit.path("evidence_id").asString()).isEqualTo(sample.document().items().getFirst().id().toString())
					.isNotEqualTo(hit.path("asset_id").asString());
				assertThat(hit.path("revision_id").asString()).isEqualTo(sample.document().revision().id().toString());
				assertThat(hit.path("asset_id").asString()).isEqualTo(sample.asset().id().toString());
			}
			Decision decision;
			if (index < 4) {
				var name = switch (index) {
					case 0 -> "get_case_context"; case 1 -> "search_evidence"; case 2 -> "get_evidence_detail"; default -> "propose_slots";
				};
				var arguments = switch (index) {
					case 0 -> Map.of();
					case 1 -> Map.of("query", "", "per_source", 1);
					case 2 -> Map.of("evidence_id", hit.path("evidence_id").asString(), "revision_id", hit.path("revision_id").asString());
					default -> Map.of("from", FROM, "to", TO, "duration_minutes", 30, "deadline", TO);
				};
				decision = new Decision(DecisionKind.TOOLS, List.of(new ToolRequest(name, json.valueToTree(arguments))),
					null, null, "Synthetic read-only proposal.");
			} else {
				assertThat(index).isEqualTo(4);
				var citations = List.of(new Citation(UUID.fromString(hit.path("evidence_id").asString()), UUID.fromString(hit.path("revision_id").asString())));
				var limitations = input.path("limitations").valueStream().map(value -> value.asString()).toList();
				var report = new Report(1, DmxApiSettings.REVIEW_VERSION, false,
					List.of(new Statement("Synthetic observation, not an actual model assessment.", citations)),
					List.of(new Statement("Synthetic inference requiring review.", citations)),
					List.of(new Statement("Synthetic exercise requiring separate confirmation.", citations)), limitations, citations);
				decision = new Decision(DecisionKind.REPORT, null, report, null, "Synthetic external-contract fixture report.");
			}
			return qwenChat(json.writeValueAsString(decision));
		});
	}

	@Override void record(String name, Object value) throws Exception {
		var directory = Path.of(Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")));
		Files.writeString(directory.resolve(name + ".json"), json.writeValueAsString(Map.of(
			"source", Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_SOURCE")),
			"fixture", "Real owned HTTP/MySQL and production in-process Worker/ChatClient; synthetic source checkpoints and model replies. EXTERNAL admission uses a test-only loopback transport, not a supplier, original-file or recognition-quality experiment.",
			"transport", stub.endpoint(), "result", value)), StandardOpenOption.CREATE_NEW);
	}
}
