package dev.offerflow.agents;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.*;
import dev.offerflow.assets.*;
import dev.offerflow.common.AppException;
import dev.offerflow.evidence.*;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.*;
import dev.offerflow.agents.AgentModels.*;
import static org.assertj.core.api.Assertions.*;

abstract class AgentIntegrationSupport {
	static final Instant FROM = Instant.parse("2026-12-04T09:00:00Z"), TO = FROM.plus(Duration.ofDays(1));
	@Value("${local.server.port}") int port;
	@Autowired AgentService agents;
	@Autowired AgentMapper mapper;
	@Autowired AgentSources sources;
	@Autowired AgentTools tools;
	@Autowired AgentModel model;
	@Autowired AgentCleanup cleanup;
	@Autowired ApplicationService applications;
	@Autowired AssetService assets;
	@Autowired AssetMapper assetMapper;
	@Autowired EvidenceService evidence;
	@Autowired ParsingService parsing;
	@Autowired UsageBudgetService usage;
	@Autowired UsageMapper usageMapper;
	@Autowired UsageRecoveryService recovery;
	@Autowired JobService jobs;
	@Autowired JobMapper jobMapper;
	@Autowired JdbcTemplate db;
	@Autowired JsonMapper json;
	@Autowired PasswordEncoder passwords;
	@Autowired PlatformTransactionManager transactions;
	@Autowired @Qualifier(AgentService.STEP) JobWorker.Handler handler;
	@Autowired @Qualifier(ParsingService.STEP) JobWorker.Handler parsingHandler;
	final List<Client> clients = new ArrayList<>();
	Client alice, bob;

	@BeforeEach void fixture() throws Exception {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).matches("offerflow_(?:upgrade_)?agent_(core|live)_[a-f0-9]{12}");
		alice = new Client(); bob = new Client();
	}
	@AfterEach void cleanOwnedRows() {
		for (var client : clients) {
			for (var table : List.of("plan_resources", "plan_submissions", "plan_confirmations", "plan_drafts",
					"notifications", "reminder_runs", "interview_reminders", "interview_reminder_settings")) remove(table, client.id);
			for (var action : db.queryForList("SELECT id FROM agent_actions WHERE owner_id=? ORDER BY sequence DESC", String.class, client.id.toString())) {
				db.update("DELETE FROM agent_actions WHERE owner_id=? AND id=?", client.id.toString(), action);
			}
			for (var table : List.of("agent_sources", "agent_executions", "agent_inputs", "usage_reservations", "agent_runs", "evidence_bodies")) remove(table, client.id);
			for (var id : db.queryForList("SELECT id FROM evidence_revisions WHERE owner_id=? ORDER BY version DESC", String.class, client.id.toString())) {
				db.update("DELETE FROM evidence_revisions WHERE owner_id=? AND id=?", client.id.toString(), id);
			}
			for (var table : List.of("evidence_fragments", "evidence_documents")) remove(table, client.id);
			for (var id : db.queryForList("SELECT id FROM material_parses WHERE owner_id=? ORDER BY created_at DESC,id DESC", String.class, client.id.toString())) {
				db.update("DELETE FROM material_parses WHERE owner_id=? AND id=?", client.id.toString(), id);
			}
			for (var table : List.of("usage_slot_recoveries", "usage_execution_slots", "usage_budgets", "asset_runs", "assets",
					"outbox_recoveries", "outbox_events", "job_steps", "processing_jobs", "job_input_snapshots", "idempotency_records",
					"calendar_events", "learning_task_completions", "learning_tasks", "availability_windows", "calendar_state", "application_material_versions", "jd_snapshots",
					"resume_versions", "application_stage_history", "interviews", "applications")) remove(table, client.id);
			db.update("DELETE FROM usage_concurrency_scopes WHERE scope_key=?", "owner:" + client.id);
			db.update("DELETE FROM users WHERE id=?", client.id.toString());
			client.http.close();
		}
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_reservations", Integer.class)).isZero();
		db.update("DELETE FROM usage_budgets WHERE owner_id IS NULL AND budget_key LIKE 'demo:global:%'");
		clients.clear();
	}
	private void remove(String table, UUID owner) { db.update("DELETE FROM " + table + " WHERE owner_id=?", owner.toString()); }
	record Sample(AssetModels.View asset, EvidenceModels.Document document) {}
	Sample sample(Client client) {
		var asset = ready(client, 1);
		return new Sample(asset, importEvidence(client, asset));
	}
	EvidenceModels.Document importEvidence(Client client, AssetModels.View asset) {
		var parse = parsing.create(client.id, asset.id(), UUID.randomUUID(), new ParsingModels.Create(asset.version(), ParsingModels.Scenario.SUCCESS, true));
		var event = jobMapper.envelope(parse.job().dispatches().getFirst().id());
		assertThat(new JobWorker(jobs, Map.of(ParsingService.STEP, parsingHandler), UUID.randomUUID(), json).process(event).persistence())
			.isEqualTo(JobModels.FinishStatus.COMMITTED);
		var done = parsing.get(client.id, parse.id());
		return evidence.importParse(client.id, asset.id(), UUID.randomUUID(),
			new EvidenceModels.Import(parse.id(), asset.version(), done.job().version(), 0L, true));
	}
	AssetModels.View ready(Client client, int pages) {
		var fresh = assets.initialize(client.id, UUID.randomUUID(),
			new AssetModels.Initialize(client.application, client.interview, "synthetic-agent.pdf", "application/pdf", AssetModels.Kind.PDF, 100));
		var upload = assets.beginUpload(client.id, fresh.id(), fresh.version());
		var digest = new AssetModels.Digest("b".repeat(64), 100);
		assets.stageUpload(client.id, fresh.id(), upload.uploadToken(), digest);
		var stored = assets.recordStored(client.id, fresh.id(), upload.uploadToken(), digest);
		var queued = assets.complete(client.id, fresh.id(), UUID.randomUUID(), new AssetModels.VersionInput(stored.version()));
		var lease = jobs.claim(jobMapper.envelope(queued.verification().dispatches().getFirst().id()), UUID.randomUUID()).lease();
		jobs.complete(lease, json.writeValueAsString(new AssetModels.Verification(fresh.id(), digest.sha256(), true, null,
			new AssetModels.Media(AssetModels.Format.PDF, digest.sha256(), 100, null, null, null, pages))));
		return assets.get(client.id, fresh.id());
	}
	InputRequest input(Client client, List<Selection> selected) {
		var app = applications.detail(client.id, client.application);
		var interview = applications.interview(client.id, client.application, client.interview);
		return new InputRequest("Review synthetic selected material; no formal writes.", app.version(), interview.version(),
			app.materialRevision(), selected, true, true, FROM, TO);
	}
	Create request(Client client, Sample sample, Scenario scenario) {
		return new Create(client.application, client.interview, input(client,
			List.of(new Selection(sample.asset().id(), sample.document().revision().id(), true))), scenario, true);
	}
	View submit(Sample sample, Scenario scenario) { return agents.create(alice.id, UUID.randomUUID(), request(alice, sample, scenario)); }
	JobModels.Envelope event(View view) {
		var job = jobs.get(jobMapper.workerJob(view.job().id()).ownerId(), view.job().id());
		var step = job.steps().getFirst();
		var event = job.dispatches().stream().filter(item -> item.stepId().equals(step.id()) && item.attempt() == step.attempt() + 1).findFirst();
		return jobMapper.envelope(event.orElseGet(() -> job.dispatches().getLast()).id());
	}
	JobModels.Lease claim(View view) {
		var claim = jobs.claim(event(view), UUID.randomUUID());
		assertThat(claim.status()).isEqualTo(JobModels.ClaimStatus.ACQUIRED);
		return claim.lease();
	}
	JobWorker worker(JobWorker.Handler chosen) { return new JobWorker(jobs, Map.of(AgentService.STEP, chosen), UUID.randomUUID(), json); }
	JobWorker.Handler withModel(AgentModel chosen) { return new AgentHandler(agents, tools, chosen, usage, json); }
	View execute(View view) {
		worker(handler).process(event(view));
		return agents.get(alice.id, view.id());
	}
	void due(UUID job) {
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", job.toString());
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", job.toString());
	}
	void expire(UUID job) { db.update("UPDATE job_steps SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RUNNING'", job.toString()); }
	long count(String table, UUID owner) { return db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=?", Long.class, owner.toString()); }
	void noFormalWrites() {
		for (var table : List.of("learning_tasks", "calendar_events", "interview_reminders", "notifications")) {
			assertThat(count(table, alice.id)).as(table + " requires explicit formal confirmation").isZero();
		}
	}
	View parsed(HttpResponse<byte[]> response, int expected) { status(response, expected); return json.readValue(response.body(), View.class); }
	static void status(HttpResponse<byte[]> response, int expected) {
		assertThat(response.statusCode()).withFailMessage("Expected %s, got %s: %s", expected, response.statusCode(),
			new String(response.body(), StandardCharsets.UTF_8)).isEqualTo(expected);
	}
	static void code(Runnable operation, String code) {
		assertThatExceptionOfType(AppException.class).isThrownBy(operation::run).satisfies(failure -> assertThat(failure.code()).isEqualTo(code));
	}
	static <T> List<T> concurrently(Callable<T> first, Callable<T> second) throws Exception {
		var barrier = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var a = pool.submit(() -> { barrier.await(); return first.call(); });
			var b = pool.submit(() -> { barrier.await(); return second.call(); });
			barrier.countDown();
			return List.of(a.get(25, TimeUnit.SECONDS), b.get(25, TimeUnit.SECONDS));
		}
	}
	void record(String name, Object value) throws Exception {
		var directory = Path.of(Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")));
		Files.createDirectories(directory);
		Files.writeString(directory.resolve(name + ".json"), json.writeValueAsString(Map.of(
			"source", Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_SOURCE")),
			"fixture", "Synthetic metadata and verification checkpoint; real MySQL/HTTP, deterministic model, no ASR/OCR or S3 claim",
			"result", value)));
	}
	final class Client {
		final UUID id = UUID.randomUUID(), application, interview;
		final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
			.connectTimeout(Duration.ofSeconds(5)).build();
		Client() throws Exception {
			clients.add(this);
			var username = "agent-" + id;
			var password = UUID.randomUUID().toString();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic agent','UTC',UTC_TIMESTAMP(6))",
				id.toString(), username, passwords.encode(password));
			db.update("INSERT INTO calendar_state (owner_id) VALUES (?)", id.toString());
			application = applications.create(id, UUID.randomUUID(), new ApplicationModels.CreateApplication("Synthetic company", "Synthetic role", null,
				null, ApplicationModels.Stage.INTERVIEWING, "Synthetic JD, not a command.", "Synthetic resume, not a credential.", null)).id();
			interview = applications.addInterview(id, application, new ApplicationModels.InterviewInput("Synthetic round",
				ApplicationModels.InterviewStatus.COMPLETED, null, 0L)).id();
			status(send("POST", "/api/auth/login", ("username=" + username + "&password=" + password).getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/x-www-form-urlencoded", "X-CSRF-TOKEN", csrf())), 200);
		}
		String csrf() throws Exception {
			var response = send("GET", "/api/auth/csrf", null, Map.of()); status(response, 200);
			return json.readTree(response.body()).get("token").asString();
		}
		HttpResponse<byte[]> get(String path) throws Exception { return send("GET", path, null, Map.of("X-Expected-User", id.toString())); }
		HttpResponse<byte[]> write(String path, Object body, UUID key) throws Exception {
			var headers = new HashMap<>(Map.of("Content-Type", "application/json", "X-CSRF-TOKEN", csrf(), "X-Expected-User", id.toString()));
			if (key != null) headers.put("Idempotency-Key", key.toString());
			return send("POST", path, json.writeValueAsBytes(body), headers);
		}
		HttpResponse<byte[]> send(String method, String path, byte[] body, Map<String, String> headers) throws Exception {
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(25))
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
			headers.forEach(request::header);
			return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
		}
	}
}
