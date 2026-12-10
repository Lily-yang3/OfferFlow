package dev.offerflow.agents;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.assets.*;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.*;
import dev.offerflow.providers.*;
import static dev.offerflow.providers.OpenAiFixture.*;
import static org.assertj.core.api.Assertions.*;

/** Real original-file/API/Worker path; only model transport/replies are test-only loopback fixtures. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=true",
	"spring.datasource.username=${OFFERFLOW_DB_USER}"})
@ActiveProfiles("integration")
@Import(TextCandidateAdapterIT.Protocol.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TextCandidateAdapterIT extends AgentIntegrationSupport {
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
	@Autowired AssetHandlers assetHandlers;
	@Autowired AssetSettings storage;
	Path output, root;
	String applicationPassword;

	@Override @BeforeEach void fixture() throws Exception {
		var run = UUID.fromString(Objects.requireNonNull(System.getenv("OFFERFLOW_EVAL_RUN_ID")));
		var nonce = run.toString().replace("-", "").substring(0, 12);
		dev.offerflow.evals.EvaluationScope.database(db, "offerflow_eval_" + nonce);
		assertThat(storage.endpoint().getHost()).isEqualTo("127.0.0.1");
		assertThat(storage.workspaceId()).isEqualTo(nonce);
		assertThat(settings.mode()).isEqualTo(OpenAiSettings.Mode.EXTERNAL);
		alice = new Client(); bob = new Client();
		applicationPassword = UUID.randomUUID().toString();
		db.update("UPDATE users SET password_hash=? WHERE id=?", passwords.encode(applicationPassword), alice.id.toString());
		root = Path.of(Objects.requireNonNull(System.getenv("OFFERFLOW_TEXT_ADAPTER_ROOT"))).toRealPath();
		output = Path.of(Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR"))).resolve("text-adapter");
		Files.createDirectory(output, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
		stub.reset();
	}

	@Override @AfterEach void cleanOwnedRows() {
		super.cleanOwnedRows();
		db.update("DELETE FROM usage_budgets WHERE owner_id IS NULL AND budget_key LIKE 'dmxapi:global:%'");
		stub.assertHealthy();
	}

	@Test void adapterImportsTheActualCarrierBindsTimeAndSourcesAndObservesOneRunWithoutReopeningIt() throws Exception {
		var batchPath = output.resolve("batch");
		node("prepare", "prepare", batchPath.toString());
		var batchBytes = Files.readAllBytes(batchPath.resolve("batch.json"));
		var batch = json.readTree(batchBytes);
		assertThat(batch.path("scenes")).hasSize(32);
		var source = Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_SOURCE"));
		assertThat(source).matches("[a-f0-9]{64}");
		var product = productionClasses();
		var launch = Map.of("kind", "OFFLINE_CLASS_PATH_TEST_NOT_SUPPLIER_PERMISSION",
			"source_sha256", source, "production_classes", product, "api", "http://127.0.0.1:" + port,
			"worker", "In-process production JobWorker; direct owned outbox envelopes, not a Rabbit delivery test.",
			"model_transport", stub.endpoint().toString(), "real_credentials", false);
		write("launch.json", launch);
		var runtime = Map.of("schema_version", "offerflow-text-runtime/1", "execution_kind", "OFFLINE_FIXTURE", "base_url", "http://127.0.0.1:" + port,
			"source_sha256", source, "product_artifact_sha256", digest(json.writeValueAsBytes(product)),
			"launch_proof_sha256", digest(Files.readAllBytes(output.resolve("launch.json"))),
			"policy", settings.policy(DmxApiSettings.Channel.REVIEW),
			"accounts", Map.of("OF022", Map.of("owner_id", alice.id, "username", "agent-" + alice.id, "password_env", "OFFERFLOW_TEXT_PASSWORD_OF022")));
		write("offline-runtime.json", runtime);
		var permission = new LinkedHashMap<String, Object>();
		permission.put("schema_version", "offerflow-text-approval/1");
		permission.put("batch_id", batch.path("id").asString());
		permission.put("batch_sha256", digest(batchBytes));
		permission.put("runtime_sha256", digest(Files.readAllBytes(output.resolve("offline-runtime.json"))));
		permission.put("adapter_sha256", batch.path("adapter").path("sha256").asString());
		permission.put("scene_ids", List.of("OF022"));
		permission.put("maximum_runs", 1);
		permission.put("maximum_model_requests", 8);
		permission.put("maximum_cny_micros", 3_000_000);
		permission.put("execute_one_run_per_scene", true);
		permission.put("authorization_reference", "OFFLINE_FIXTURE_NOT_PROVIDER_PERMISSION");
		write("offline-fixture-permission.json", permission);
		modelReplies();
		var active = new AtomicBoolean(true);
		try (var pool = Executors.newSingleThreadExecutor()) {
			var worker = pool.submit(() -> {
				var dispatcher = new JobWorker(jobs, Map.of(AgentService.STEP, handler, ParsingService.STEP, parsingHandler,
					"asset.verify", (JobWorker.Handler) assetHandlers::verify), UUID.randomUUID(), json);
				while (active.get()) {
					var pending = db.queryForList("""
						SELECT e.id FROM outbox_events e
						JOIN job_steps s ON s.owner_id=e.owner_id AND s.id=e.step_id
						WHERE e.owner_id=? AND e.available_at<=UTC_TIMESTAMP(6)
						AND s.state IN ('QUEUED','RETRY_WAIT') AND e.attempt=s.attempt+1
						ORDER BY e.available_at,e.id
						""", String.class, alice.id.toString());
					for (var id : pending) dispatcher.process(jobMapper.envelope(UUID.fromString(id)));
					Thread.sleep(25);
				}
				return true;
			});
			try {
				var result = node("execute", "execute", batchPath.toString(), output.resolve("offline-runtime.json").toString(),
					output.resolve("offline-fixture-permission.json").toString());
				assertThat(result.path("results").get(0).path("state").asString()).isEqualTo("COMPLETED");
				var id = UUID.fromString(result.path("results").get(0).path("run_id").asString());
				var view = agents.get(alice.id, id);
				assertThat(view.report()).isNotNull();
				assertThat(view.usage().calls()).isEqualTo(6);
				assertThat(view.usage().unknownMicros()).isEqualTo(1_800_000);
				assertThat(view.usage().settledMicros()).isZero();
				assertThat(stub.requests()).hasSize(6);
				assertThat(count("agent_runs", alice.id)).isEqualTo(1);
				assertThat(count("plan_drafts", alice.id)).isEqualTo(1);
				assertThat(count("calendar_events", alice.id)).isEqualTo(2);
				assertThat(count("learning_tasks", alice.id)).isEqualTo(1);
				for (var table : List.of("plan_confirmations", "plan_submissions", "plan_resources", "interview_reminders", "notifications")) {
					assertThat(count(table, alice.id)).as(table + ": no candidate formal writes").isZero();
				}
				var aliases = json.readTree(Files.readString(batchPath.resolve("scenes/OF022/sources.json")));
				assertThat(aliases.path("aliases").path("events")).hasSize(2);
				assertThat(aliases.path("aliases").path("tasks").get(0).path("original").path("minutes").intValue()).isEqualTo(45);
				var document = aliases.path("aliases").path("sources").get(0).path("document");
				assertThat(document.path("revision").path("change_kind").asString()).isEqualTo("MANUAL_EDIT");
				assertThat(document.path("revision").path("simulated").booleanValue()).isTrue();
				assertThat(document.path("revision").path("source_sha256").asString())
					.isEqualTo("ec38b01f268416828319e14f5e8abc3ab8d7bb7e35f5ee175d90c1c731c7f01e");
				assertThat(view.input().contentJson()).contains("2026-12-14T01:00:00Z");
				assertThat(view.report().sources()).containsExactly(new Citation(
					UUID.fromString(document.path("items").get(0).path("id").asString()),
					UUID.fromString(document.path("revision").path("id").asString())));
				var before = mapper.actions(alice.id, id);
				node("observe", "observe", batchPath.toString(), output.resolve("offline-runtime.json").toString(),
					output.resolve("offline-fixture-permission.json").toString());
				node("second-execute", "execute", batchPath.toString(), output.resolve("offline-runtime.json").toString(),
					output.resolve("offline-fixture-permission.json").toString());
				assertThat(stub.requests()).hasSize(6);
				assertThat(mapper.actions(alice.id, id)).isEqualTo(before);
				assertThat(agents.get(alice.id, id).usage()).isEqualTo(view.usage());
				assertThat(count("agent_runs", alice.id)).isEqualTo(1);
				assertThat(count("plan_drafts", alice.id)).isEqualTo(1);
				node("export", "export", batchPath.toString(), output.resolve("quality").toString());
				var exported = Files.readAllLines(output.resolve("quality/observations.jsonl")).stream().map(json::readTree)
					.filter(row -> "OF022".equals(row.path("scene_id").asString())).findFirst().orElseThrow();
				assertThat(exported.path("status").asString()).isEqualTo("success");
				assertThat(exported.path("provider_attempts").isNull()).isTrue();
				assertThat(exported.path("usage").isNull()).isTrue();
				assertThat(exported.path("factual_claim_ids").isNull()).isTrue();
				assertThat(exported.path("cost").path("pending").asString()).isEqualTo("1.800000");
				assertThat(json.readTree(Files.readString(output.resolve("quality/manifest.json"))).path("variants").get(0).path("model").asString())
					.isEqualTo("loopback-fixture/qwen-plus-contract");
				write("native-result.json", Map.of("source", source, "view", view, "actions", before,
					"reservations", db.queryForList("SELECT state,reserved_micros,settled_micros,actual_units FROM usage_reservations WHERE agent_run_id=?", id.toString()),
					"requests", stub.requests(), "scope", "One synthetic loopback integration instance, not a real OF022 model-quality result.",
					"production_classes", product));
			} finally { active.set(false); worker.get(60, TimeUnit.SECONDS); }
		}
	}

	private void modelReplies() {
		var turn = new AtomicInteger();
		stub.respond(request -> {
			var index = turn.getAndIncrement();
			var input = json.readTree(request.json().path("messages").get(1).path("content").asString());
			assertThat(input.toString()).doesNotContain("source_group", "independent_human", "key_point_ids", "gold/", "control/", "image_url", "file_data");
			Decision decision;
			if (index < 5) {
				var name = switch (index) {
					case 0 -> "get_case_context"; case 1 -> "search_evidence"; case 2 -> "get_calendar";
					case 3 -> "get_learning_history"; default -> "propose_slots";
				};
				var arguments = switch (index) {
					case 0 -> Map.of();
					case 1 -> Map.of("query", "", "per_source", 1);
					case 2 -> Map.of("from", "2026-12-14T01:00:00Z", "to", "2026-12-21T01:00:00Z");
					case 3 -> Map.of("limit", 5);
					default -> Map.of("from", "2026-12-15T09:00:00Z", "to", "2026-12-21T01:00:00Z",
						"duration_minutes", 45, "deadline", "2026-12-16T01:00:00Z");
				};
				decision = new Decision(DecisionKind.TOOLS, List.of(new ToolRequest(name, json.valueToTree(arguments))), null, null, "Synthetic fixture read-only tool.");
			} else {
				assertThat(index).isEqualTo(5);
				var fragment = db.queryForObject("SELECT id FROM evidence_fragments WHERE owner_id=?", String.class, alice.id.toString());
				var revision = db.queryForObject("SELECT id FROM evidence_revisions WHERE owner_id=? AND change_kind='MANUAL_EDIT'", String.class, alice.id.toString());
				var citations = List.of(new Citation(UUID.fromString(fragment), UUID.fromString(revision)));
				var limitations = input.path("limitations").valueStream().map(value -> value.asString()).toList();
				var report = new Report(1, DmxApiSettings.REVIEW_VERSION, false,
					List.of(new Statement("Synthetic fixture observation; not a model-quality judgment.", citations)),
					List.of(new Statement("Synthetic fixture inference; no semantic score.", citations)),
					List.of(new Statement("Synthetic 45-minute exercise; draft only.", citations)), limitations, citations);
				decision = new Decision(DecisionKind.REPORT, null, report, null, "Synthetic fixture report.");
			}
			return qwenChat(json.writeValueAsString(decision));
		});
	}

	private tools.jackson.databind.JsonNode node(String name, String... arguments) throws Exception {
		var command = new ArrayList<>(List.of(Objects.requireNonNull(System.getenv("OFFERFLOW_TEXT_NODE")), root.resolve("evals/text-candidate.mjs").toString()));
		command.addAll(List.of(arguments));
		write(name + ".command.json", Map.of("command", command, "cwd", root.toString(), "environment", List.of("OFFERFLOW_TEXT_PASSWORD_OF022"),
			"credential", "Fresh test account only; value and digest are not recorded."));
		for (var extension : List.of(".stdout", ".stderr")) {
			Files.createFile(output.resolve(name + extension), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		}
		var process = new ProcessBuilder(command).directory(root.toFile())
			.redirectOutput(output.resolve(name + ".stdout").toFile()).redirectError(output.resolve(name + ".stderr").toFile());
		process.environment().clear();
		process.environment().put("OFFERFLOW_TEXT_PASSWORD_OF022", applicationPassword);
		var child = process.start();
		var finished = child.waitFor(360, TimeUnit.SECONDS);
		if (!finished) { child.destroyForcibly(); assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue(); }
		write(name + ".execution.json", Map.of("pid", child.pid(), "finished_in_bound", finished, "exit_code", child.exitValue()));
		assertThat(finished).as("bounded Node adapter process").isTrue();
		assertThat(child.exitValue()).withFailMessage("Node %s: %s", name, Files.readString(output.resolve(name + ".stderr"))).isZero();
		var stdout = Files.readString(output.resolve(name + ".stdout"));
		assertThat(stdout).doesNotContain(applicationPassword);
		return json.readTree(stdout);
	}

	private List<Map<String, Object>> productionClasses() throws Exception {
		var classes = Path.of("target/classes").toRealPath();
		var records = new ArrayList<Map<String, Object>>();
		try (var paths = Files.walk(classes)) {
			for (var path : paths.filter(Files::isRegularFile).filter(path -> path.toString().endsWith(".class")).sorted().toList()) {
				records.add(Map.of("path", classes.relativize(path).toString(), "sha256", digest(Files.readAllBytes(path)), "bytes", Files.size(path)));
			}
		}
		assertThat(records).isNotEmpty();
		return List.copyOf(records);
	}
	private String digest(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}
	private void write(String name, Object value) throws Exception {
		var path = output.resolve(name);
		Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		Files.writeString(path, json.writeValueAsString(value), StandardCharsets.UTF_8);
	}
}
