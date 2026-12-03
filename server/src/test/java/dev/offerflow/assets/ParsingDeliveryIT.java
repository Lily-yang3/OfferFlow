package dev.offerflow.assets;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.agents.AgentModels;
import dev.offerflow.agents.AgentService;
import dev.offerflow.applications.ApplicationModels;
import dev.offerflow.applications.ApplicationService;
import dev.offerflow.jobs.*;
import dev.offerflow.evidence.*;
import dev.offerflow.parsing.*;
import dev.offerflow.parsing.ParsingModels.*;
import static org.assertj.core.api.Assertions.*;

/** Real originals, HTTP, MySQL, RabbitMQ and production worker; its demo adapter deliberately does not recognize bytes. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "offerflow.agents.demo-enabled=true")
@ActiveProfiles("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ParsingDeliveryIT {
	@Value("${local.server.port}") int port;
	@Autowired AssetService assets;
	@Autowired AssetMapper assetMapper;
	@Autowired AssetSettings settings;
	@Autowired S3Client s3;
	@Autowired ParsingService parses;
	@Autowired UsageBudgetService usage;
	@Autowired EvidenceService evidenceService;
	@Autowired AgentService agents;
	@Autowired ApplicationService applications;
	@Autowired JobService jobs;
	@Autowired JobMapper jobMapper;
	@Autowired JdbcTemplate db;
	@Autowired JsonMapper json;
	@Autowired PasswordEncoder passwords;
	private Path evidence, workerLog;
	private Process worker;
	private RabbitSettings rabbit;
	private Client client;
	private int workerNumber;
	private boolean isolated, routesCreated;

	@BeforeAll void boundaries() throws Exception {
		dev.offerflow.evals.EvaluationScope.database(db, "offerflow_upgrade_parsinglive_[a-f0-9]{12}");
		dev.offerflow.evals.EvaluationScope.storage(settings);
		assertThat(parses.capabilities().demoEnabled()).isTrue();
		assertThat(parses.capabilities().realProviderEnabled()).isFalse();
		assertThat(agents.capabilities().demoEnabled()).isTrue();
		assertThat(agents.capabilities().realProviderEnabled()).isFalse();
		rabbit = new RabbitSettings("127.0.0.1", Integer.parseInt(System.getenv("OFFERFLOW_RABBIT_PORT")),
			System.getenv("OFFERFLOW_RABBIT_USERNAME"), System.getenv("OFFERFLOW_RABBIT_PASSWORD"),
			System.getenv("OFFERFLOW_RABBIT_VIRTUALHOST"), "offerflow.parsing.it." + UUID.randomUUID(),
			"offerflow.parsing.it." + UUID.randomUUID(), "parsing");
		dev.offerflow.evals.EvaluationScope.rabbitPort(rabbit.port());
		isolated = true;
		evidence = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "parsing-delivery-evidence-");
		Files.writeString(Path.of("target/parsing-delivery-evidence-dir.txt"), evidence.toString());
		Files.writeString(evidence.resolve("scope.json"), json.writeValueAsString(Map.of("schema",
			db.queryForObject("SELECT DATABASE()", String.class), "bucket", settings.bucket(), "queue", rabbit.queue(),
			"exchange", rabbit.exchange(), "adapter", DemoProvider.VERSION, "simulated", true,
			"real_external_calls", 0, "source_verification", "Production S3 store and network-disabled media inspector")));
	}

	@BeforeEach void account() throws Exception { routesCreated = false; client = new Client(); }

	@AfterEach void cleanup() throws Exception {
		stopWorker(false);
		if (routesCreated) {
			try (var connection = broker(); var channel = connection.createChannel()) {
				channel.queueDelete(rabbit.queue()); channel.queueDelete(rabbit.queue() + ".rejected");
				channel.exchangeDelete(rabbit.exchange()); channel.exchangeDelete(rabbit.exchange() + ".rejected");
			}
		}
		if (client == null) return;
		for (var action : db.queryForList("SELECT id FROM agent_actions WHERE owner_id=? ORDER BY sequence DESC", String.class, client.id.toString())) {
			db.update("DELETE FROM agent_actions WHERE owner_id=? AND id=?", client.id.toString(), action);
		}
		for (var table : List.of("agent_sources", "agent_executions", "agent_inputs")) {
			db.update("DELETE FROM " + table + " WHERE owner_id=?", client.id.toString());
		}
		db.update("DELETE FROM evidence_bodies WHERE owner_id=?", client.id.toString());
		for (var id : db.queryForList("SELECT id FROM evidence_revisions WHERE owner_id=? ORDER BY version DESC", String.class, client.id.toString())) {
			db.update("DELETE FROM evidence_revisions WHERE owner_id=? AND id=?", client.id.toString(), id);
		}
		db.update("DELETE FROM evidence_fragments WHERE owner_id=?", client.id.toString());
		db.update("DELETE FROM evidence_documents WHERE owner_id=?", client.id.toString());
		for (var key : db.queryForList("SELECT object_key FROM assets WHERE owner_id=?", String.class, client.id.toString())) {
			s3.deleteObject(b -> b.bucket(settings.bucket()).key(key));
		}
		db.update("DELETE FROM usage_reservations WHERE owner_id=?", client.id.toString());
		db.update("DELETE FROM agent_runs WHERE owner_id=?", client.id.toString());
		db.update("DELETE FROM usage_slot_recoveries WHERE owner_id=?", client.id.toString());
		db.update("DELETE FROM usage_execution_slots WHERE owner_id=?", client.id.toString());
		for (var id : db.queryForList("SELECT id FROM material_parses WHERE owner_id=? ORDER BY created_at DESC,id DESC", String.class, client.id.toString())) {
			db.update("DELETE FROM material_parses WHERE owner_id=? AND id=?", client.id.toString(), id);
		}
		for (var table : List.of("usage_budgets", "asset_runs", "assets", "outbox_recoveries", "outbox_events", "job_steps",
				"processing_jobs", "job_input_snapshots", "idempotency_records", "calendar_state",
				"application_material_versions", "jd_snapshots", "resume_versions", "application_stage_history", "interviews", "applications")) {
			db.update("DELETE FROM " + table + " WHERE owner_id=?", client.id.toString());
		}
		db.update("DELETE FROM users WHERE id=?", client.id.toString());
		db.update("DELETE FROM usage_concurrency_scopes WHERE scope_key=?", "owner:" + client.id);
		client.http.close();
		db.update("DELETE FROM usage_budgets WHERE owner_id IS NULL AND budget_key LIKE 'demo:global:%'");
	}

	@AfterAll void emptyOwnedBucket() {
		if (!isolated) return;
		assertThat(db.queryForObject("SELECT COUNT(*) FROM assets", Integer.class)).isZero();
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_reservations", Integer.class)).isZero();
		assertThat(s3.listObjectsV2(b -> b.bucket(settings.bucket())).contents()).isEmpty();
	}

	@Test void everyExistingKindUsesRealVerifiedMetadataAndExplicitlySyntheticDurableText() throws Exception {
		var sources = new LinkedHashMap<String, byte[]>();
		sources.put("synthetic.wav", SyntheticAssets.wav());
		sources.put("synthetic.png", SyntheticAssets.image("png", 24, 16));
		sources.put("synthetic.pdf", SyntheticAssets.pdf(2, false, 1));
		var queued = new LinkedHashMap<String, UUID>();
		for (var entry : sources.entrySet()) queued.put(entry.getKey(), upload(entry.getKey(), entry.getValue()).id());
		startWorker();
		var results = new ArrayList<Map<String, Object>>();
		for (var entry : queued.entrySet()) {
			var ready = waitAsset(entry.getValue(), AssetModels.State.READY);
			assertThat(ready.media().sha256()).isEqualTo(SyntheticAssets.sha256(sources.get(entry.getKey())));
			var requested = create(ready, Scenario.SUCCESS);
			var done = waitParse(requested.id(), JobModels.JobState.COMPLETED, 1);
			assertThat(done.result().simulated()).isTrue();
			assertThat(done.result().sourceSha256()).isEqualTo(ready.media().sha256());
			assertThat(done.result().segments()).allSatisfy(segment -> assertThat(segment.text()).contains("模拟"));
			assertThat(client.get("/api/assets/" + ready.id() + "/original").body()).isEqualTo(sources.get(entry.getKey()));
			assertThat(done.usage().calls()).isEqualTo(1);
			assertThat(done.usage().settledMicros()).isEqualTo(ready.kind() == AssetModels.Kind.PDF ? 2_000_000 : 1_000_000);
			switch (ready.kind()) {
				case AUDIO -> {
					assertThat(done.result().segments().getFirst().startMillis()).isZero();
					assertThat(done.result().segments().getFirst().endMillis()).isEqualTo(1000);
					assertThat(done.result().segments().getFirst().page()).isNull();
				}
				case IMAGE -> assertThat(done.result().segments().getFirst().page()).isNull();
				case PDF -> assertThat(done.result().segments()).extracting(Segment::page).containsExactly(1, 2);
			}
			var originalEvidence = importEvidence(ready, done);
			var fragment = originalEvidence.items().getFirst();
			assertThat(fragment.locator().available()).isFalse();
			assertThat(fragment.locator().reason()).isEqualTo("SIMULATED_SOURCE");
			var corrected = evidenceDocument(client.write("/api/evidence/" + fragment.id() + "/revisions",
				new EvidenceModels.Edit(1L, "Synthetic manual correction for " + entry.getKey(), false, "Synthetic provenance retained"), UUID.randomUUID()), 201);
			assertThat(corrected.revision().simulated()).isTrue();
			assertThat(corrected.items().getFirst().id()).isEqualTo(fragment.id());
			assertThat(evidenceService.reference(client.id, fragment.id(), originalEvidence.revision().id()).revision().current()).isFalse();
			assertThat(client.get("/api/assets/" + ready.id() + "/original").body()).isEqualTo(sources.get(entry.getKey()));
			results.add(Map.of("file", entry.getKey(), "verified_media", ready.media(), "parse", done,
				"evidence_import", originalEvidence, "manual_revision", corrected, "real_original_location_available", false));
		}
		Files.writeString(evidence.resolve("three-kind-results.json"), json.writeValueAsString(results));
	}

	@Test void pendingWorkSurvivesProductionRestartAndRedeliveryDoesNotChangeCheckpointOrUsage() throws Exception {
		var source = upload("synthetic.pdf", SyntheticAssets.pdf(1, false, 1));
		startWorker();
		var ready = waitAsset(source.id(), AssetModels.State.READY);
		stopWorker(false);
		var queued = create(ready, Scenario.SUCCESS);
		assertThat(queued.job().state()).isEqualTo(JobModels.JobState.QUEUED);
		assertThat(queued.usage().calls()).isZero();
		startWorker();
		var complete = waitParse(queued.id(), JobModels.JobState.COMPLETED, 1);
		var imported = importEvidence(ready, complete);
		var event = jobMapper.envelope(complete.job().dispatches().getFirst().id());
		var beforeDuplicates = receipts(event.eventId(), "DUPLICATE");
		var publisher = new RabbitPublisher(rabbit, json);
		for (int n = 0; n < 2; n++) assertThat(publisher.publish(event)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		until(() -> receipts(event.eventId(), "DUPLICATE") >= beforeDuplicates + 2, Duration.ofSeconds(15));
		until(() -> jobMapper.outbox(client.id, complete.job().id()).getFirst().state() == JobModels.PublishState.PUBLISHED, Duration.ofSeconds(10));
		stopWorker(false);
		startWorker();
		var restored = parse(client.get("/api/parses/" + queued.id()), 200);
		assertThat(restored.result()).isEqualTo(complete.result());
		assertThat(restored.usage()).isEqualTo(complete.usage());
		assertThat(restored.job().steps().getFirst().resultId()).isEqualTo(complete.job().steps().getFirst().resultId());
		assertThat(evidenceService.get(client.id, ready.id()).document()).isEqualTo(imported);
		Files.writeString(evidence.resolve("restart-redelivery.json"), json.writeValueAsString(Map.of(
			"job", restored.job().id(), "checkpoint", restored.job().steps().getFirst().resultId(),
			"attempts", restored.job().steps().getFirst().attempt(), "calls", restored.usage().calls(),
			"duplicate_messages", 2, "queue_before_worker_restart", true, "evidence_revision", imported.revision().id())));
	}

	@Test void productionDemoFailuresKeepTheirUsageAndShareTheFiniteAutomaticAndExplicitRetryBudget() throws Exception {
		var source = upload("synthetic.pdf", SyntheticAssets.pdf(1, false, 1));
		startWorker();
		var ready = waitAsset(source.id(), AssetModels.State.READY);
		var limited = create(ready, Scenario.RATE_LIMIT_ONCE);
		var rate = waitParse(limited.id(), JobModels.JobState.RETRY_WAIT, 1);
		assertThat(rate.problem()).isEqualTo(Problem.RATE_LIMITED);
		assertThat(rate.usage().settledMicros()).isZero();
		due(rate.job().id());
		var resumed = waitParse(limited.id(), JobModels.JobState.COMPLETED, 2);
		assertThat(resumed.usage().calls()).isEqualTo(2);
		assertThat(resumed.usage().settledMicros()).isEqualTo(1_000_000);
		var timeout = create(ready, Scenario.TIMEOUT_UNKNOWN);
		var exhausted = exhaust(timeout);
		assertThat(exhausted.usage().unknownMicros()).isEqualTo(3_000_000);
		var key = UUID.randomUUID();
		var input = new JobModels.VersionInput(exhausted.job().version());
		var next = parse(client.write("/api/parses/" + exhausted.id() + "/retry", input, key), 200);
		assertThat(parse(client.write("/api/parses/" + exhausted.id() + "/retry", input, key), 200).id()).isEqualTo(next.id());
		var finalFailure = exhaust(next);
		assertThat(finalFailure.usage().calls()).isEqualTo(6);
		assertThat(finalFailure.usage().unknownMicros()).isEqualTo(6_000_000);
		assertThat(finalFailure.usage().settledMicros()).isZero();
		assertThat(finalFailure.canRetry()).isFalse();
		assertStatus(client.write("/api/parses/" + next.id() + "/retry",
			new JobModels.VersionInput(finalFailure.job().version()), UUID.randomUUID()), 409);
		var invalid = create(ready, Scenario.INVALID_RESPONSE);
		var rejected = waitParse(invalid.id(), JobModels.JobState.FAILED, 1);
		assertThat(rejected.problem()).isEqualTo(Problem.INVALID_RESPONSE);
		assertThat(rejected.canRetry()).isFalse();
		assertThat(rejected.result()).isNull();
		assertThat(rejected.usage().settledMicros()).isEqualTo(1_000_000);
		Files.writeString(evidence.resolve("finite-failure-recovery.json"), json.writeValueAsString(Map.of(
			"rate_limit", rate, "resumed", resumed, "timeout_first", exhausted, "timeout_final", finalFailure, "invalid", rejected,
			"backoff", "Durable retry timestamps explicitly accelerated in this isolated test; provider outcomes are synthetic")));
	}

	@Test void deletionInvalidatesQueuedParsingAndARealLateMessageCannotReopenTheResult() throws Exception {
		var source = upload("synthetic.pdf", SyntheticAssets.pdf(1, false, 1));
		startWorker();
		var ready = waitAsset(source.id(), AssetModels.State.READY);
		stopWorker(false);
		var queued = create(ready, Scenario.SUCCESS);
		var event = jobMapper.envelope(queued.job().dispatches().getFirst().id());
		assertStatus(client.write("/api/assets/" + ready.id() + "/delete",
			new AssetModels.VersionInput(ready.version()), UUID.randomUUID()), 200);
		assertStatus(client.get("/api/parses/" + queued.id()), 404);
		startWorker();
		waitAsset(ready.id(), AssetModels.State.DELETED);
		var beforeStale = receipts(event.eventId(), "STALE");
		assertThat(new RabbitPublisher(rabbit, json).publish(event)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		until(() -> receipts(event.eventId(), "STALE") > beforeStale, Duration.ofSeconds(15));
		assertThat(jobs.get(client.id, queued.job().id()).state()).isEqualTo(JobModels.JobState.EXPIRED);
		assertThat(usage.summary(client.id, queued.id()).calls()).isZero();
		assertThat(jobMapper.steps(client.id, queued.job().id()).getFirst().resultJson()).isNull();
		assertStatus(client.get("/api/parses/" + queued.id()), 404);
		assertStatus(client.get("/api/assets/" + queued.assetId() + "/parses"), 404);
		var marker = s3.headObject(b -> b.bucket(settings.bucket()).key(assetMapper.row(client.id, ready.id()).objectKey()));
		assertThat(marker.contentLength()).isZero();
		assertThat(marker.metadata()).containsEntry("offerflow-deleted", "permanent-empty-v1");
		Files.writeString(evidence.resolve("deleted-late-delivery.json"), json.writeValueAsString(Map.of(
			"asset", ready.id(), "parse", queued.id(), "late_event", event.eventId(), "state", "EXPIRED",
			"calls", 0, "result_read_http_status", 404, "retained_original_bytes", 0)));
	}

	@Test void killedProductionAdmissionRollsBackItsReservationAndRecoversOneChargedInvocation() throws Exception {
		var source = upload("synthetic.pdf", SyntheticAssets.pdf(1, false, 1));
		startWorker();
		var ready = waitAsset(source.id(), AssetModels.State.READY);
		var key = "demo:global:" + jobMapper.now().atOffset(java.time.ZoneOffset.UTC).toLocalDate();
		db.update("INSERT INTO usage_budgets (budget_key,limit_micros,call_limit) VALUES (?,10000000000,2000)", key);
		var dataSource = Objects.requireNonNull(db.getDataSource());
		View requested;
		try (var held = dataSource.getConnection()) {
			held.setAutoCommit(false);
			try (var lock = held.prepareStatement("SELECT budget_key FROM usage_budgets WHERE budget_key=? FOR UPDATE")) {
				lock.setString(1, key);
				try (var row = lock.executeQuery()) { assertThat(row.next()).isTrue(); }
			}
			requested = create(ready, Scenario.SUCCESS);
			until(() -> db.queryForObject("""
				SELECT COUNT(*) FROM information_schema.processlist WHERE DB=DATABASE() AND COMMAND='Query'
				AND INFO LIKE 'INSERT INTO usage_budgets%'
				""", Integer.class) > 0, Duration.ofSeconds(15));
			assertThat(jobs.get(client.id, requested.job().id()).state()).isEqualTo(JobModels.JobState.RUNNING);
			assertThat(usage.summary(client.id, requested.id()).calls()).isZero();
			stopWorker(true);
			held.rollback();
		}
		assertThat(usage.summary(client.id, requested.id()).calls()).isZero();
		db.update("UPDATE job_steps SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RUNNING'", requested.job().id().toString());
		startWorker();
		var complete = waitParse(requested.id(), JobModels.JobState.COMPLETED, 2);
		assertThat(complete.usage().calls()).isEqualTo(1);
		assertThat(complete.usage().settledMicros()).isEqualTo(1_000_000);
		assertThat(complete.usage().unknownMicros()).isZero();
		Files.writeString(evidence.resolve("killed-admission-recovery.json"), json.writeValueAsString(Map.of(
			"job", complete.job().id(), "attempts", 2, "durable_invocations", 1, "settled_micros", 1_000_000,
			"fault", "SIGKILL of the owned production worker blocked before admission commit on a real usage-budget row lock",
			"lease", "The isolated lease timestamp was accelerated after the killed transaction rolled back")));
	}

	@Test void completedEvidenceIsPurgedAfterRealCleanupLateRedeliveryAndWorkerRestart() throws Exception {
		var uploaded = upload("synthetic-evidence.pdf", SyntheticAssets.pdf(1, false, 1));
		startWorker();
		var ready = waitAsset(uploaded.id(), AssetModels.State.READY);
		var parsed = waitParse(create(ready, Scenario.SUCCESS).id(), JobModels.JobState.COMPLETED, 1);
		var document = importEvidence(ready, parsed);
		var reference = "/api/evidence/" + document.items().getFirst().id() + "?revision=" + document.revision().id();
		assertStatus(client.get(reference), 200);
		var event = jobMapper.envelope(parsed.job().dispatches().getFirst().id());
		assertStatus(client.write("/api/assets/" + ready.id() + "/delete",
			new AssetModels.VersionInput(ready.version()), UUID.randomUUID()), 200);
		assertStatus(client.get(reference), 404);
		var deleted = waitAsset(ready.id(), AssetModels.State.DELETED);
		assertThat(deleted.deletion().originalErased()).isTrue();
		assertThat(deleted.deletion().derivedPurged()).isTrue();
		var beforeDuplicates = receipts(event.eventId(), "DUPLICATE");
		assertThat(new RabbitPublisher(rabbit, json).publish(event)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		until(() -> receipts(event.eventId(), "DUPLICATE") > beforeDuplicates, Duration.ofSeconds(15));
		stopWorker(false);
		startWorker();
		assertStatus(client.get(reference), 404);
		assertStatus(client.get("/api/assets/" + ready.id() + "/evidence/revisions/" + document.revision().id()), 404);
		assertThat(evidenceService.search(client.id, client.application, client.interview, null, null, 20).items()).isEmpty();
		assertThat(s3.headObject(b -> b.bucket(settings.bucket()).key(assetMapper.row(client.id, ready.id()).objectKey())).contentLength()).isZero();
		for (var table : List.of("evidence_bodies", "evidence_fragments", "evidence_revisions", "evidence_documents")) {
			assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=?", Integer.class, client.id.toString())).isZero();
		}
		assertThat(jobMapper.input(client.id, parsed.job().inputSnapshotId()).content()).isEqualTo("{\"purged\":true}");
		assertThat(jobMapper.steps(client.id, parsed.job().id()).getFirst().resultJson()).isEqualTo("{\"purged\":true}");
		assertThat(usage.summary(client.id, parsed.id()).calls()).isEqualTo(1);
		assertThat(usage.summary(client.id, parsed.id()).settledMicros()).isEqualTo(1_000_000);
		Files.writeString(evidence.resolve("evidence-deletion-restart.json"), json.writeValueAsString(Map.of(
			"asset", ready.id(), "evidence", document.items().getFirst().id(), "revision", document.revision().id(),
			"read_status_after_restart", 404, "late_event", event.eventId(), "retained_original_bytes", 0,
			"evidence_rows_remaining", 0, "private_input_and_checkpoint", "purged",
			"usage_calls_preserved", 1, "settled_micros_preserved", 1_000_000)));
	}

	@Test void realOriginalCleanupPurgesCompletedAndUnknownReviewsAcrossRestartAndBrokerRedelivery() throws Exception {
		var targetBytes = SyntheticAssets.pdf(1, false, 1);
		var retainedBytes = SyntheticAssets.pdf(2, false, 1);
		var uploaded = upload("synthetic-review.pdf", targetBytes);
		var retainedUpload = upload("synthetic-retained.pdf", retainedBytes);
		startWorker();
		var target = waitAsset(uploaded.id(), AssetModels.State.READY);
		var retained = waitAsset(retainedUpload.id(), AssetModels.State.READY);
		var document = importEvidence(target, waitParse(create(target, Scenario.SUCCESS).id(), JobModels.JobState.COMPLETED, 1));
		var retainedDocument = importEvidence(retained, waitParse(create(retained, Scenario.SUCCESS).id(), JobModels.JobState.COMPLETED, 1));
		assertThat(client.get("/api/assets/" + target.id() + "/original").body()).isEqualTo(targetBytes);
		var selections = List.of(new AgentModels.Selection(target.id(), document.revision().id(), true),
			new AgentModels.Selection(retained.id(), retainedDocument.revision().id(), true));
		var requested = createReview(selections, AgentModels.Scenario.SUCCESS);
		var complete = waitReview(requested.id(), AgentModels.State.COMPLETED);
		assertThat(complete.report().simulated()).isTrue();
		assertThat(complete.usage().calls()).isEqualTo(7);
		var unknown = createReview(selections, AgentModels.Scenario.TIMEOUT_UNKNOWN);
		for (var attempt = 1; attempt < 3; attempt++) {
			waitReview(unknown.id(), AgentModels.State.RETRY_WAIT);
			due(unknown.job().id());
			final int nextAttempt = attempt + 1;
			until(() -> jobs.get(client.id, unknown.job().id()).steps().getFirst().attempt() == nextAttempt, Duration.ofSeconds(40));
		}
		var failed = waitReview(unknown.id(), AgentModels.State.FAILED);
		assertThat(failed.usage().unknownMicros()).isEqualTo(3_000_000);
		var completedEvent = jobMapper.envelope(complete.job().dispatches().getFirst().id());
		var failedEvent = jobMapper.envelope(failed.job().dispatches().getFirst().id());
		var privateAction = complete.actions().getFirst().id();
		var usageRows = db.queryForList("SELECT * FROM usage_reservations WHERE owner_id=? ORDER BY id", client.id.toString());
		var budgets = db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key");
		stopWorker(false);
		var deleting = asset(client.write("/api/assets/" + target.id() + "/delete",
			new AssetModels.VersionInput(target.version()), UUID.randomUUID()), 200);
		assertThat(deleting.state()).isEqualTo(AssetModels.State.DELETING);
		assertThat(jobs.get(client.id, complete.job().id()).inputAvailable()).isFalse();
		assertThat(jobs.get(client.id, failed.job().id()).inputAvailable()).isFalse();
		assertStatus(client.get("/api/analyses/" + complete.id()), 404);
		startWorker();
		var deleted = waitAsset(target.id(), AssetModels.State.DELETED);
		assertThat(deleted.deletion().originalErased()).isTrue();
		assertThat(deleted.deletion().derivedPurged()).isTrue();
		assertThat(deleted.cleanup().steps()).allSatisfy(step -> assertThat(step.state()).isEqualTo(JobModels.StepState.COMPLETED));
		var marker = s3.headObject(b -> b.bucket(settings.bucket()).key(assetMapper.row(client.id, target.id()).objectKey()));
		assertThat(marker.contentLength()).isZero();
		assertThat(marker.metadata()).containsEntry("offerflow-deleted", "permanent-empty-v1");
		var duplicates = receipts(completedEvent.eventId(), "DUPLICATE");
		var stale = receipts(failedEvent.eventId(), "STALE");
		var publisher = new RabbitPublisher(rabbit, json);
		assertThat(publisher.publish(completedEvent)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		assertThat(publisher.publish(failedEvent)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		until(() -> receipts(completedEvent.eventId(), "DUPLICATE") > duplicates && receipts(failedEvent.eventId(), "STALE") > stale,
			Duration.ofSeconds(15));
		stopWorker(false);
		startWorker();
		assertStatus(client.get("/api/assets/" + target.id() + "/original"), 409);
		assertStatus(client.get("/api/evidence/" + document.items().getFirst().id() + "?revision=" + document.revision().id()), 404);
		for (var run : List.of(complete.id(), failed.id())) {
			assertStatus(client.get("/api/analyses/" + run), 404);
			assertStatus(client.get("/api/analyses/" + run + "/history"), 404);
			assertThat(db.queryForObject("SELECT COUNT(*) FROM agent_inputs WHERE run_id=? AND content_json IS NOT NULL", Integer.class, run.toString())).isZero();
			assertThat(db.queryForObject("SELECT COUNT(*) FROM agent_actions WHERE run_id=? AND (request_json IS NOT NULL OR response_json IS NOT NULL OR summary IS NOT NULL)",
				Integer.class, run.toString())).isZero();
			assertThat(db.queryForObject("SELECT COUNT(*) FROM agent_sources WHERE run_id=? AND (revision_id IS NOT NULL OR document_id IS NOT NULL)",
				Integer.class, run.toString())).isZero();
		}
		assertStatus(client.get("/api/analyses/" + complete.id() + "/actions/" + privateAction), 404);
		var list = client.get("/api/applications/" + client.application + "/interviews/" + client.interview + "/analyses");
		assertStatus(list, 200);
		assertThat(json.readTree(list.body()).get("items").size()).isZero();
		assertThat(jobMapper.input(client.id, complete.job().inputSnapshotId()).content()).isEqualTo("{\"purged\":true}");
		assertThat(jobMapper.input(client.id, failed.job().inputSnapshotId()).content()).isEqualTo("{\"purged\":true}");
		assertThat(jobMapper.steps(client.id, complete.job().id()).getFirst().resultJson()).isEqualTo("{\"redacted\":true}");
		assertThat(jobMapper.steps(client.id, failed.job().id()).getFirst().resultJson()).isNull();
		assertThat(usage.agentSummary(client.id, complete.id())).isEqualTo(complete.usage());
		assertThat(usage.agentSummary(client.id, failed.id())).isEqualTo(failed.usage());
		assertThat(db.queryForList("SELECT * FROM usage_reservations WHERE owner_id=? ORDER BY id", client.id.toString())).isEqualTo(usageRows);
		assertThat(db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key")).isEqualTo(budgets);
		assertThat(client.get("/api/assets/" + retained.id() + "/original").body()).isEqualTo(retainedBytes);
		assertThat(evidenceService.revision(client.id, retained.id(), retainedDocument.revision().id())).isEqualTo(retainedDocument);
		assertThat(evidenceService.search(client.id, client.application, client.interview, null, null, 20).items())
			.isNotEmpty().allSatisfy(item -> assertThat(item.assetId()).isEqualTo(retained.id()));
		try (var files = Files.walk(settings.spoolDirectory())) {
			assertThat(files.filter(path -> path.getFileName().toString().startsWith("asset-")).toList()).isEmpty();
		}
		for (var table : List.of("learning_tasks", "calendar_events", "interview_reminders", "notifications")) {
			assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=?", Integer.class, client.id.toString())).isZero();
		}
		Files.writeString(evidence.resolve("review-deletion-restart.json"), json.writeValueAsString(Map.of(
			"asset", deleted, "completed_run", complete.id(), "failed_run", failed.id(),
			"real_original_sha256", SyntheticAssets.sha256(targetBytes), "original_barrier_metadata", marker.metadata(),
			"completed_redelivery", "DUPLICATE", "failed_redelivery", "STALE",
			"unknown_micros_preserved", 3_000_000, "ledger_unchanged", true,
			"retained_source_sha256", SyntheticAssets.sha256(retainedBytes))));
	}

	private AgentModels.View createReview(List<AgentModels.Selection> selected, AgentModels.Scenario scenario) throws Exception {
		var application = applications.detail(client.id, client.application);
		var interview = applications.interview(client.id, client.application, client.interview);
		var from = Instant.parse("2026-12-04T09:00:00Z");
		var request = new AgentModels.Create(client.application, client.interview, new AgentModels.InputRequest(
			"Review synthetic originals without formal writes.", application.version(), interview.version(), application.materialRevision(),
			selected, true, true, from, from.plus(Duration.ofDays(1))), scenario, true);
		var response = client.write("/api/analyses", request, UUID.randomUUID());
		assertStatus(response, 202);
		return json.readValue(response.body(), AgentModels.View.class);
	}

	private AgentModels.View waitReview(UUID id, AgentModels.State state) throws Exception {
		until(() -> agents.get(client.id, id).state() == state, Duration.ofSeconds(45));
		var response = client.get("/api/analyses/" + id);
		assertStatus(response, 200);
		return json.readValue(response.body(), AgentModels.View.class);
	}

	private EvidenceModels.Document importEvidence(AssetModels.View asset, View parsed) throws Exception {
		return evidenceDocument(client.write("/api/assets/" + asset.id() + "/evidence",
			new EvidenceModels.Import(parsed.id(), asset.version(), parsed.job().version(), 0L, true), UUID.randomUUID()), 201);
	}
	private EvidenceModels.Document evidenceDocument(HttpResponse<byte[]> response, int status) {
		assertStatus(response, status); return json.readValue(response.body(), EvidenceModels.Document.class);
	}

	private AssetModels.View upload(String name, byte[] bytes) throws Exception {
		var format = UploadPolicy.extension(name);
		var fresh = asset(client.write("/api/assets", new AssetModels.Initialize(client.application, client.interview,
			name, format.contentType(), format.kind(), bytes.length), UUID.randomUUID()), 201);
		var stored = asset(client.send("PUT", "/api/assets/" + fresh.id() + "/content?version=" + fresh.version(), bytes,
			Map.of("Content-Type", "application/octet-stream", "X-CSRF-TOKEN", client.csrf(), "X-Expected-User", client.id.toString())), 200);
		return asset(client.write("/api/assets/" + stored.id() + "/complete",
			new AssetModels.VersionInput(stored.version()), UUID.randomUUID()), 200);
	}
	private View create(AssetModels.View asset, Scenario scenario) throws Exception {
		return parse(client.write("/api/assets/" + asset.id() + "/parses", new Create(asset.version(), scenario, true), UUID.randomUUID()), 201);
	}
	private AssetModels.View waitAsset(UUID id, AssetModels.State state) throws Exception {
		until(() -> assets.get(client.id, id).state() == state, Duration.ofSeconds(90));
		return asset(client.get("/api/assets/" + id), 200);
	}
	private View waitParse(UUID id, JobModels.JobState state, int attempt) throws Exception {
		until(() -> {
			var current = parses.get(client.id, id);
			return current.job().state() == state && current.job().steps().getFirst().attempt() == attempt;
		}, Duration.ofSeconds(40));
		return parse(client.get("/api/parses/" + id), 200);
	}
	private View exhaust(View view) throws Exception {
		for (int attempt = 1; attempt < 3; attempt++) {
			waitParse(view.id(), JobModels.JobState.RETRY_WAIT, attempt);
			due(view.job().id());
		}
		return waitParse(view.id(), JobModels.JobState.FAILED, 3);
	}
	private void due(UUID job) {
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", job.toString());
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", job.toString());
	}
	private long receipts(UUID event, String claim) {
		try {
			return Files.readAllLines(workerLog).stream().filter(line -> line.startsWith("{")).map(json::readTree)
				.filter(node -> node.has("event") && node.has("event_id") && node.has("claim")
					&& node.get("event").asString().equals("job_execution") && node.get("event_id").asString().equals(event.toString())
					&& node.get("claim").asString().equals(claim)).count();
		} catch (IOException failure) { throw new IllegalStateException(failure); }
	}
	private void startWorker() throws Exception {
		assertThat(worker).isNull();
		var classpath = System.getProperty("surefire.test.class.path");
		assertThat(classpath).isNotBlank();
		workerLog = evidence.resolve("production-worker-" + (++workerNumber) + ".log");
		var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(), "-cp", classpath,
			dev.offerflow.OfferFlowApplication.class.getName(), "--worker", "--spring.profiles.active=integration",
			"--offerflow.rabbit.exchange=" + rabbit.exchange(), "--offerflow.rabbit.queue=" + rabbit.queue(),
			"--offerflow.rabbit.routing-key=" + rabbit.routingKey(), "--offerflow.parsing.demo-enabled=true", "--offerflow.agents.demo-enabled=true");
		worker = builder.redirectErrorStream(true).redirectOutput(workerLog.toFile()).start();
		until(() -> {
			assertThat(worker.isAlive()).as("Production worker exited; inspect %s", workerLog).isTrue();
			try { return Files.readString(workerLog).contains("\"event\":\"job_runtime_ready\""); }
			catch (IOException failure) { throw new IllegalStateException(failure); }
		}, Duration.ofSeconds(40));
		routesCreated = true;
		assertThat(Files.readString(workerLog)).contains("\"handler_count\":6", "\"event\":\"reminder_scheduler_ready\"");
	}
	private void stopWorker(boolean injectedKill) throws Exception {
		if (worker == null) return;
		if (injectedKill) worker.destroyForcibly(); else worker.destroy();
		boolean forcedCleanup = !worker.waitFor(10, TimeUnit.SECONDS);
		if (forcedCleanup) worker.destroyForcibly();
		assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue();
		Files.writeString(Path.of(workerLog + ".json"), json.writeValueAsString(Map.of(
			"main", "dev.offerflow.OfferFlowApplication --worker", "pid", worker.pid(), "exit_code", worker.exitValue(),
			"production_handlers", true, "provider", DemoProvider.VERSION, "real_external_calls", 0,
			"injected_sigkill", injectedKill, "forced_cleanup", forcedCleanup)));
		worker = null;
		assertThat(forcedCleanup).as("Normal stop must not rely on external escalation").isFalse();
	}
	private com.rabbitmq.client.Connection broker() throws Exception {
		var factory = new com.rabbitmq.client.ConnectionFactory();
		factory.setHost(rabbit.host()); factory.setPort(rabbit.port()); factory.setUsername(rabbit.username());
		factory.setPassword(rabbit.password()); factory.setVirtualHost(rabbit.virtualHost()); factory.setAutomaticRecoveryEnabled(false);
		return factory.newConnection("offerflow-parsing-integration");
	}
	private static void until(BooleanSupplier ready, Duration timeout) throws Exception {
		long end = System.nanoTime() + timeout.toNanos();
		while (!ready.getAsBoolean()) {
			if (System.nanoTime() >= end) throw new AssertionError("Timed out waiting for real parsing infrastructure");
			Thread.sleep(100);
		}
	}
	private View parse(HttpResponse<byte[]> response, int status) { assertStatus(response, status); return json.readValue(response.body(), View.class); }
	private AssetModels.View asset(HttpResponse<byte[]> response, int status) {
		assertStatus(response, status); return json.readValue(response.body(), AssetModels.View.class);
	}
	private static void assertStatus(HttpResponse<byte[]> response, int status) { assertThat(response.statusCode()).isEqualTo(status); }
	private final class Client {
		final UUID id = UUID.randomUUID(), application, interview;
		final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
			.connectTimeout(Duration.ofSeconds(5)).build();
		Client() throws Exception {
			var username = "parse-live-" + id;
			var password = UUID.randomUUID().toString();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic parsing','UTC',UTC_TIMESTAMP(6))",
				id.toString(), username, passwords.encode(password));
			db.update("INSERT INTO calendar_state (owner_id) VALUES (?)", id.toString());
			application = applications.create(id, UUID.randomUUID(), new ApplicationModels.CreateApplication("Synthetic parsing",
				"Synthetic role", null, null, ApplicationModels.Stage.INTERVIEWING, "Synthetic JD.", "Synthetic resume.", null)).id();
			interview = applications.addInterview(id, application,
				new ApplicationModels.InterviewInput("Synthetic round", ApplicationModels.InterviewStatus.COMPLETED, null, 0L)).id();
			assertStatus(send("POST", "/api/auth/login", ("username=" + username + "&password=" + password).getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/x-www-form-urlencoded", "X-CSRF-TOKEN", csrf())), 200);
		}
		String csrf() throws Exception {
			var response = send("GET", "/api/auth/csrf", null, Map.of());
			assertStatus(response, 200); return json.readTree(response.body()).get("token").asString();
		}
		HttpResponse<byte[]> get(String path) throws Exception { return send("GET", path, null, Map.of("X-Expected-User", id.toString())); }
		HttpResponse<byte[]> write(String path, Object body, UUID key) throws Exception {
			var headers = new HashMap<>(Map.of("Content-Type", "application/json", "X-CSRF-TOKEN", csrf(), "X-Expected-User", id.toString()));
			if (key != null) headers.put("Idempotency-Key", key.toString());
			return send("POST", path, json.writeValueAsBytes(body), headers);
		}
		HttpResponse<byte[]> send(String method, String path, byte[] body, Map<String, String> headers) throws Exception {
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(120))
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
			headers.forEach(request::header);
			return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
		}
	}
}
