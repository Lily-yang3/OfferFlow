package dev.offerflow.assets;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.*;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.assets.AssetModels.*;
import static org.assertj.core.api.Assertions.*;

/** Explicit suite: real owned MySQL, RustFS, RabbitMQ, constrained tools and the production worker main. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AssetStorageIT {
	@Value("${local.server.port}") int port;
	@Autowired AssetService assets;
	@Autowired AssetMapper mapper;
	@Autowired AssetSettings settings;
	@Autowired OriginalStore store;
	@Autowired S3Client s3;
	@Autowired AssetHandlers handlers;
	@Autowired JobService jobs;
	@Autowired JobMapper jobMapper;
	@Autowired JdbcTemplate db;
	@Autowired JsonMapper json;
	@Autowired PasswordEncoder passwords;
	private Path evidence;
	private Client alice;
	private Client bob;
	private Process worker;
	private Path workerLog;
	private RabbitSettings rabbit;
	private int workerNumber;
	private boolean routesCreated;
	private boolean isolatedBoundariesVerified;

	@BeforeAll void boundaries() throws Exception {
		dev.offerflow.evals.EvaluationScope.database(db, "offerflow_upgrade_assetlive_[a-f0-9]{12}");
		dev.offerflow.evals.EvaluationScope.storage(settings);
		isolatedBoundariesVerified = true;
		evidence = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "asset-live-evidence-");
		Files.writeString(Path.of("target/asset-live-evidence-dir.txt"), evidence.toString());
		rabbit = new RabbitSettings("127.0.0.1", Integer.parseInt(System.getenv("OFFERFLOW_RABBIT_PORT")),
			System.getenv("OFFERFLOW_RABBIT_USERNAME"), System.getenv("OFFERFLOW_RABBIT_PASSWORD"),
			System.getenv("OFFERFLOW_RABBIT_VIRTUALHOST"), "offerflow.asset.it." + UUID.randomUUID(),
			"offerflow.asset.it." + UUID.randomUUID(), "assets");
		dev.offerflow.evals.EvaluationScope.rabbitPort(rabbit.port());
		Files.writeString(evidence.resolve("isolated-scope.json"), json.writeValueAsString(Map.of("schema",
			db.queryForObject("SELECT DATABASE()", String.class), "bucket", settings.bucket(), "queue", rabbit.queue(), "exchange", rabbit.exchange())));
		var versions = control(List.of("docker", "--context", settings.dockerContext(), "run", "--rm", "--pull=never",
			"--label", "dev.offerflow.workspace=" + settings.workspaceId(),
			"--label", "dev.offerflow.eval.run=" + System.getenv("OFFERFLOW_EVAL_RUN_ID"),
			"--network", "none", "--read-only", settings.inspectorImage(), "timeout", "--signal=KILL", "30",
			"dpkg-query", "-W", "ffmpeg", "poppler-utils"));
		assertThat(versions).contains("7:7.1.5-0+deb13u1", "25.03.0-5+deb13u4");
		Files.writeString(evidence.resolve("installed-media-versions.txt"), versions);
	}

	@BeforeEach void accounts() throws Exception { routesCreated = false; alice = new Client(); bob = new Client(); }

	@AfterEach void cleanup() throws Exception {
		stopWorker();
		if (routesCreated) {
			try (var connection = broker(); var channel = connection.createChannel()) {
				channel.queueDelete(rabbit.queue()); channel.queueDelete(rabbit.queue() + ".rejected");
				channel.exchangeDelete(rabbit.exchange()); channel.exchangeDelete(rabbit.exchange() + ".rejected");
			}
		}
		for (var client : new Client[]{alice, bob}) {
			if (client == null) continue;
			for (var key : db.queryForList("SELECT object_key FROM assets WHERE owner_id=?", String.class, client.id.toString())) {
				// Only after test producers/workers stopped; never applied to the application's permanent barriers.
				s3.deleteObject(b -> b.bucket(settings.bucket()).key(key));
			}
			for (var table : List.of("asset_runs", "assets", "outbox_recoveries", "outbox_events", "job_steps",
					"processing_jobs", "job_input_snapshots", "idempotency_records", "calendar_state", "interviews", "applications")) {
				db.update("DELETE FROM " + table + " WHERE owner_id=?", client.id.toString());
			}
			db.update("DELETE FROM users WHERE id=?", client.id.toString());
			client.http.close();
		}
	}

	@AfterAll void emptyTestBucket() {
		if (!isolatedBoundariesVerified) return;
		assertThat(db.queryForObject("SELECT COUNT(*) FROM assets", Integer.class)).isZero();
		assertThat(s3.listObjectsV2(b -> b.bucket(settings.bucket())).contents()).isEmpty();
		// The runner owns this bucket across suites and removes its isolated storage volume at the end.
	}

	@Test void authenticatedUploadQueueVerificationOriginalAndDeletionUseRealBytes() throws Exception {
		var bytes = SyntheticAssets.pdf(2, false, 1);
		var key = UUID.randomUUID();
		var input = new Initialize(alice.application, alice.interview, "synthetic.pdf", "application/pdf", Kind.PDF, bytes.length);
		var created = view(alice.write("POST", "/api/assets", input, key), 201);
		assertThat(view(alice.write("POST", "/api/assets", input, key), 201).id()).isEqualTo(created.id());
		assertStatus(bob.get("/api/assets/" + created.id()), 404);
		assertStatus(bob.get("/api/assets?application=" + alice.application + "&interview=" + alice.interview), 404);
		assertStatus(bob.write("POST", "/api/assets/" + created.id() + "/delete", new VersionInput(0L), UUID.randomUUID()), 404);
		assertStatus(alice.send("POST", "/api/assets/" + created.id() + "/delete", json.writeValueAsBytes(new VersionInput(0L)),
			Map.of("Content-Type", "application/json", "X-CSRF-TOKEN", "invalid-test-token")), 403);
		assertStatus(bob.send("PUT", "/api/assets/" + created.id() + "/content?version=0", bytes,
			Map.of("Content-Type", "application/octet-stream", "X-CSRF-TOKEN", bob.csrf(), "X-Expected-User", alice.id.toString())), 401);
		var stored = view(alice.upload(created, bytes), 200);
		assertThat(stored.state()).isEqualTo(State.WAITING_CONFIRMATION);
		assertThat(stored.canDownload()).isFalse();
		assertStatus(alice.get("/api/assets/" + created.id() + "/original"), 409);
		assertStatus(alice.upload(created, bytes), 409);
		var completeKey = UUID.randomUUID();
		var queued = view(alice.write("POST", path(stored, "complete"), new VersionInput(stored.version()), completeKey), 200);
		assertThat(view(alice.write("POST", path(stored, "complete"), new VersionInput(stored.version()), completeKey), 200)
			.verification().id()).isEqualTo(queued.verification().id());
		assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE owner_id=?", Integer.class, alice.id.toString())).isEqualTo(1);
		startWorker();
		var ready = waitState(created.id(), State.READY);
		assertThat(ready.media().pages()).isEqualTo(2);
		assertThat(ready.media().sha256()).isEqualTo(SyntheticAssets.sha256(bytes));
		var changedBytes = bytes.clone(); changedBytes[changedBytes.length - 8] ^= 1;
		assertStatus(alice.upload(ready, changedBytes), 409);
		var original = alice.get(path(ready, "original"));
		assertStatus(original, 200);
		assertThat(original.body()).isEqualTo(bytes);
		assertThat(original.headers().firstValue("Cache-Control")).contains("no-store");
		assertThat(original.headers().firstValue("Content-Type")).contains("application/pdf");
		assertThat(original.headers().firstValue("Content-Disposition").orElseThrow()).startsWith("attachment;");
		assertStatus(bob.get(path(ready, "original")), 404);
		try (var anonymous = HttpClient.newHttpClient()) {
			assertStatus(anonymous.send(HttpRequest.newBuilder(URI.create(settings.endpoint() + "/" + settings.bucket()
				+ "/" + mapper.row(alice.id, ready.id()).objectKey())).GET().build(), HttpResponse.BodyHandlers.ofByteArray()), 403);
		}
		var checkpoint = ready.verification().steps().getFirst().resultId();
		var event = jobMapper.envelope(ready.verification().dispatches().getFirst().id());
		assertThat(new RabbitPublisher(rabbit, json).publish(event)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		until(() -> {
			try { return Files.readString(workerLog).lines().anyMatch(line -> line.contains("\"claim\":\"DUPLICATE\"") && line.contains(event.eventId().toString())); }
			catch (IOException failure) { throw new IllegalStateException(failure); }
		}, Duration.ofSeconds(10));
		assertThat(assets.get(alice.id, ready.id()).verification().steps().getFirst().resultId()).isEqualTo(checkpoint);
		assertThat(assets.get(alice.id, ready.id()).verification().steps().getFirst().attempt()).isEqualTo(1);
		var deleting = view(alice.write("POST", path(ready, "delete"), new VersionInput(ready.version()), UUID.randomUUID()), 200);
		assertThat(deleting.canDownload()).isFalse();
		assertStatus(alice.get(path(ready, "original")), 409);
		var deleted = waitState(ready.id(), State.DELETED);
		var marker = s3.headObject(b -> b.bucket(settings.bucket()).key(mapper.row(alice.id, deleted.id()).objectKey()));
		assertThat(marker.contentLength()).isZero();
		assertThat(marker.metadata()).containsExactlyEntriesOf(Map.of("offerflow-deleted", "permanent-empty-v1"));
	}

	@Test void everySupportedFormatIsActuallyDecodedByTheProductionWorker() throws Exception {
		var wav = SyntheticAssets.wav();
		Files.write(evidence.resolve("synthetic.wav"), wav);
		var inputs = new LinkedHashMap<String, byte[]>();
		inputs.put("synthetic.wav", wav);
		inputs.put("synthetic.mp3", convertAudio("mp3"));
		inputs.put("synthetic.m4a", convertAudio("m4a"));
		inputs.put("synthetic.png", SyntheticAssets.image("png", 24, 16));
		inputs.put("synthetic.jpg", SyntheticAssets.image("jpeg", 24, 16));
		inputs.put("synthetic.pdf", SyntheticAssets.pdf(1, false, 1));
		var queued = new LinkedHashMap<String, UUID>();
		for (var entry : inputs.entrySet()) queued.put(entry.getKey(), queue(entry.getKey(), entry.getValue()).id());
		startWorker();
		var results = new ArrayList<Map<String, Object>>();
		for (var entry : queued.entrySet()) {
			var ready = waitState(entry.getValue(), State.READY);
			assertThat(alice.get(path(ready, "original")).body()).isEqualTo(inputs.get(entry.getKey()));
			results.add(Map.of("file", entry.getKey(), "media", ready.media(), "attempt", ready.verification().steps().getFirst().attempt()));
		}
		Files.writeString(evidence.resolve("six-real-formats.json"), json.writeValueAsString(results));
	}

	@Test void badTypeDamagedMediaOversizedDimensionsAndEncryptedPdfAreNotReady() throws Exception {
		var inputs = List.of(
			new Rejection("false.pdf", "not a PDF".getBytes(StandardCharsets.US_ASCII), Problem.TYPE_MISMATCH),
			new Rejection("damaged.png", new byte[]{(byte)137,80,78,71,13,10,26,10,0,1,2,3}, Problem.CORRUPT_MEDIA),
			new Rejection("wide.png", SyntheticAssets.image("png", 10_001, 1), Problem.LIMIT_EXCEEDED),
			new Rejection("long.pdf", SyntheticAssets.pdf(101, false, 1), Problem.LIMIT_EXCEEDED),
			new Rejection("locked.pdf", SyntheticAssets.pdf(1, true, 1), Problem.ENCRYPTED_PDF));
		var queued = new LinkedHashMap<UUID, Rejection>();
		for (var input : inputs) queued.put(queue(input.name(), input.bytes()).id(), input);
		startWorker();
		for (var entry : queued.entrySet()) {
			var rejected = waitState(entry.getKey(), State.REJECTED);
			assertThat(rejected.problem()).as(entry.getValue().name()).isEqualTo(entry.getValue().problem());
			assertThat(rejected.canDownload()).isFalse();
			assertThat(rejected.canRetry()).isFalse();
			assertStatus(alice.get(path(rejected, "original")), 409);
			assertStatus(alice.write("POST", "/api/assets/" + rejected.id() + "/parses",
				new dev.offerflow.parsing.ParsingModels.Create(rejected.version(), dev.offerflow.parsing.ParsingModels.Scenario.SUCCESS, true), UUID.randomUUID()), 409);
			assertThat(db.queryForObject("SELECT COUNT(*) FROM material_parses WHERE asset_id=?", Integer.class, rejected.id().toString())).isZero();
		}
	}
	private record Rejection(String name, byte[] bytes, Problem problem) {}

	@Test void everyFormatEnforcesItsExactByteLimitOverRealHttp() throws Exception {
		Files.write(evidence.resolve("synthetic.wav"), SyntheticAssets.wav());
		var prefixes = Map.of(Format.WAV, SyntheticAssets.wav(), Format.MP3, convertAudio("mp3"), Format.M4A, convertAudio("m4a"),
			Format.PNG, SyntheticAssets.image("png", 2, 2), Format.JPEG, SyntheticAssets.image("jpeg", 2, 2), Format.PDF, SyntheticAssets.pdf(1, false, 1));
		var observations = new ArrayList<Map<String, Object>>();
		for (var format : Format.values()) {
			var limit = UploadPolicy.byteLimit(format.kind());
			var name = "limit-" + format.name().toLowerCase(Locale.ROOT) + "." + (format == Format.JPEG ? "jpg" : format.name().toLowerCase(Locale.ROOT));
			var before = db.queryForObject("SELECT COUNT(*) FROM assets WHERE owner_id=?", Integer.class, alice.id.toString());
			var oversized = alice.write("POST", "/api/assets",
				new Initialize(alice.application, alice.interview, name, format.contentType(), format.kind(), limit + 1), UUID.randomUUID());
			// Audio exceeds the DTO's global maximum before the narrower per-kind policy runs.
			assertStatus(oversized, format.kind() == Kind.AUDIO ? 400 : 413);
			assertThat(json.readTree(oversized.body()).get("code").asString())
				.isEqualTo(format.kind() == Kind.AUDIO ? "VALIDATION_FAILED" : "FILE_SIZE_LIMIT");
			assertThat(db.queryForObject("SELECT COUNT(*) FROM assets WHERE owner_id=?", Integer.class, alice.id.toString())).isEqualTo(before);
			var exact = view(alice.write("POST", "/api/assets",
				new Initialize(alice.application, alice.interview, name, format.contentType(), format.kind(), limit), UUID.randomUUID()), 201);
			var input = SyntheticAssets.padded(evidence, UUID.randomUUID() + ".bin", prefixes.get(format), limit);
			try {
				var stored = view(alice.uploadFile(exact, input), 200);
				assertThat(stored.state()).isEqualTo(State.WAITING_CONFIRMATION);
				var row = mapper.row(alice.id, exact.id());
				assertThat(row.expectedBytes()).isEqualTo(limit);
				assertThat(s3.headObject(b -> b.bucket(settings.bucket()).key(row.objectKey())).contentLength()).isEqualTo(limit);
			} finally { Files.delete(input); }
			var misleading = view(alice.write("POST", "/api/assets",
				new Initialize(alice.application, alice.interview, name, format.contentType(), format.kind(), limit), UUID.randomUUID()), 201);
			var larger = SyntheticAssets.padded(evidence, UUID.randomUUID() + ".bin", prefixes.get(format), limit + 1);
			try {
				var rejected = alice.uploadFile(misleading, larger);
				assertStatus(rejected, 400);
				assertThat(json.readTree(rejected.body()).get("code").asString()).isEqualTo("UPLOAD_LENGTH_MISMATCH");
				assertThat(assets.get(alice.id, misleading.id()).state()).isEqualTo(State.UPLOAD_FAILED);
				assertThat(assets.get(alice.id, misleading.id()).verification()).isNull();
				assertThat(s3.listObjectsV2(b -> b.bucket(settings.bucket()).prefix(mapper.row(alice.id, misleading.id()).objectKey())).contents()).isEmpty();
			} finally { Files.delete(larger); }
			observations.add(Map.of("format", format, "accepted_bytes", limit, "rejected_bytes", limit + 1,
				"accepted_state", "WAITING_CONFIRMATION", "boundary", "HTTP byte admission, not a claim that padded media has passed decoding"));
		}
		Files.writeString(evidence.resolve("http-byte-boundaries.json"), json.writeValueAsString(observations));
	}

	@Test void realAudioDurationBoundaryDoesNotTrustClientDuration() throws Exception {
		var observations = new ArrayList<Map<String, Object>>();
		for (long millis : new long[]{3_600_000, 3_600_001}) {
			var input = SyntheticAssets.wav(evidence, millis);
			try {
				var request = new Initialize(alice.application, alice.interview, "claimed-short.wav", "audio/wav", Kind.AUDIO, Files.size(input));
				var forged = (tools.jackson.databind.node.ObjectNode) json.valueToTree(request);
				forged.put("duration_millis", 1);
				assertStatus(alice.write("POST", "/api/assets", forged, UUID.randomUUID()), 400);
				var fresh = view(alice.write("POST", "/api/assets", request, UUID.randomUUID()), 201);
				var stored = view(alice.uploadFile(fresh, input), 200);
				var queued = view(alice.write("POST", path(stored, "complete"), new VersionInput(stored.version()), UUID.randomUUID()), 200);
				if (worker == null) startWorker();
				var result = waitState(queued.id(), millis == 3_600_000 ? State.READY : State.REJECTED);
				if (millis == 3_600_000) assertThat(result.media().durationMillis()).isEqualTo(millis);
				else {
					assertThat(result.problem()).isEqualTo(Problem.LIMIT_EXCEEDED);
					assertThat(result.canDownload()).isFalse();
					assertThat(result.media()).isNull();
				}
				observations.add(Map.of("actual_pcm_duration_millis", millis, "result", result));
			} finally { Files.delete(input); }
		}
		Files.writeString(evidence.resolve("decoded-audio-boundaries.json"), json.writeValueAsString(observations));
	}

	@Test void compressedImagePixelLimitAndDeclaredMimeMismatchAreRejected() throws Exception {
		var bomb = SyntheticAssets.compressedPng(7000, 6000);
		assertThat(bomb.length).isLessThan((int) UploadPolicy.byteLimit(Kind.IMAGE));
		var mismatch = alice.write("POST", "/api/assets",
			new Initialize(alice.application, alice.interview, "declared.pdf", "image/png", Kind.PDF, bomb.length), UUID.randomUUID());
		assertStatus(mismatch, 400);
		assertThat(json.readTree(mismatch.body()).get("code").asString()).isEqualTo("FILE_TYPE_MISMATCH");
		var pixels = queue("many-pixels.png", bomb);
		var signature = queue("wrong-signature.pdf", SyntheticAssets.image("png", 2, 2));
		startWorker();
		assertThat(waitState(pixels.id(), State.REJECTED).problem()).isEqualTo(Problem.LIMIT_EXCEEDED);
		assertThat(waitState(signature.id(), State.REJECTED).problem()).isEqualTo(Problem.TYPE_MISMATCH);
		Files.writeString(evidence.resolve("compressed-pixel-limit.json"), json.writeValueAsString(Map.of(
			"compressed_bytes", bomb.length, "width", 7000, "height", 6000, "decoded_pixels", 42_000_000, "maximum_pixels", 40_000_000)));
	}

	@Test void serverVerificationRejectsMissingAndChangedUploadedObjects() throws Exception {
		var bytes = SyntheticAssets.pdf(1, false, 1);
		var missing = queue("missing.pdf", bytes);
		var changed = queue("changed.pdf", bytes);
		s3.deleteObject(b -> b.bucket(settings.bucket()).key(mapper.row(alice.id, missing.id()).objectKey()));
		var row = mapper.row(alice.id, changed.id());
		var replacement = bytes.clone(); replacement[replacement.length - 8] ^= 1;
		s3.putObject(b -> b.bucket(settings.bucket()).key(row.objectKey()).metadata(Map.of("sha256", row.sha256())),
			RequestBody.fromBytes(replacement));
		startWorker();
		for (var id : List.of(missing.id(), changed.id())) {
			var rejected = waitState(id, State.REJECTED);
			assertThat(rejected.problem()).isEqualTo(Problem.FILE_CHANGED);
			assertThat(rejected.media()).isNull();
			assertThat(rejected.canDownload()).isFalse();
			assertStatus(alice.write("POST", "/api/assets/" + id + "/parses",
				new dev.offerflow.parsing.ParsingModels.Create(rejected.version(), dev.offerflow.parsing.ParsingModels.Scenario.SUCCESS, true), UUID.randomUUID()), 409);
			assertThat(db.queryForObject("SELECT COUNT(*) FROM material_parses WHERE asset_id=?", Integer.class, id.toString())).isZero();
		}
	}

	@Test void filenamesCannotChooseObjectKeysTemporaryPathsOrInspectorCommands() throws Exception {
		var bytes = SyntheticAssets.pdf(1, false, 1);
		for (var name : List.of("../escape.pdf", "..\\escape.pdf", "bad\nname.pdf", "bad\u0000.pdf", "bad\u007f.pdf")) {
			var before = db.queryForObject("SELECT COUNT(*) FROM assets WHERE owner_id=?", Integer.class, alice.id.toString());
			var rejected = alice.write("POST", "/api/assets",
				new Initialize(alice.application, alice.interview, name, "application/pdf", Kind.PDF, bytes.length), UUID.randomUUID());
			assertStatus(rejected, 400);
			assertThat(json.readTree(rejected.body()).get("code").asString()).isEqualTo("INVALID_FILE_NAME");
			assertThat(db.queryForObject("SELECT COUNT(*) FROM assets WHERE owner_id=?", Integer.class, alice.id.toString())).isEqualTo(before);
		}
		var literal = "quoted '; echo harmless-marker; #.pdf";
		var queued = queue(literal, bytes);
		var row = mapper.row(alice.id, queued.id());
		assertThat(row.objectKey()).isEqualTo(OriginalStore.objectKey(alice.id, queued.id())).doesNotContain(literal, "..", ";");
		startWorker();
		var ready = waitState(queued.id(), State.READY);
		assertThat(alice.get(path(ready, "original")).body()).isEqualTo(bytes);
		assertSpoolEmpty();
	}

	@Test void inspectorTimeoutRecordsFailureCleansTemporaryBytesAndUnblocksOtherWork() throws Exception {
		var queued = queue("bounded-render.pdf", SyntheticAssets.pdf(100, false, 1200));
		startWorker();
		var id = awaitRenderer();
		var started = System.nanoTime();
		control(List.of("docker", "--context", settings.dockerContext(), "pause", id));
		try {
			var waiting = waitState(queued.id(), State.RETRY_WAIT);
			assertThat(waiting.verification().steps().getFirst().lastError()).isEqualTo(JobModels.Failure.TRANSIENT_FAILURE);
			assertThat(waiting.verification().steps().getFirst().resultId()).isNull();
			assertThat(waiting.media()).isNull();
			assertThat(Duration.ofNanos(System.nanoTime() - started).toSeconds()).isBetween(60L, 105L);
			var job = jobs.get(alice.id, waiting.verification().id());
			jobs.cancel(alice.id, job.id(), job.version());
			until(() -> {
				try { return control(List.of("docker", "--context", settings.dockerContext(), "ps", "-aq", "--no-trunc", "--filter", "id=" + id)).isBlank(); }
				catch (Exception failure) { throw new IllegalStateException(failure); }
			}, Duration.ofSeconds(10));
			assertSpoolEmpty();
			var healthy = queue("after-timeout.pdf", SyntheticAssets.pdf(1, false, 1));
			assertThat(waitState(healthy.id(), State.READY).media().pages()).isEqualTo(1);
			Files.writeString(evidence.resolve("actual-inspector-timeout.json"), json.writeValueAsString(Map.of(
				"fault", "Paused this owned real pdftoppm container; the production host timeout terminated it",
				"container_id", id, "failed_attempt", waiting, "subsequent_ready", healthy.id(), "temporary_bytes_remaining", 0)));
		} finally {
			if (!control(List.of("docker", "--context", settings.dockerContext(), "ps", "-aq", "--no-trunc", "--filter", "id=" + id)).isBlank()) {
				control(List.of("docker", "--context", settings.dockerContext(), "rm", "-f", id));
			}
		}
	}

	@Test void cleanupIgnoresForgedLeaseTargetsAndCannotEraseAnotherOwnersOriginal() throws Exception {
		var bytes = SyntheticAssets.pdf(1, false, 1);
		var target = queue("owned-cleanup.pdf", bytes);
		var foreign = view(bob.write("POST", "/api/assets",
			new Initialize(bob.application, bob.interview, "retained.pdf", "application/pdf", Kind.PDF, bytes.length), UUID.randomUUID()), 201);
		var stored = view(bob.upload(foreign, bytes), 200);
		var queuedForeign = view(bob.write("POST", path(stored, "complete"), new VersionInput(stored.version()), UUID.randomUUID()), 200);
		startWorker();
		var ready = waitState(target.id(), State.READY);
		until(() -> assets.get(bob.id, queuedForeign.id()).state() == State.READY, Duration.ofSeconds(30));
		stopWorker();
		var untouched = mapper.row(bob.id, foreign.id());
		assertStatus(alice.write("POST", path(foreign, "delete"), new VersionInput(untouched.version()), UUID.randomUUID()), 404);
		assertThat(mapper.row(bob.id, foreign.id())).isEqualTo(untouched);
		var deleting = view(alice.write("POST", path(ready, "delete"), new VersionInput(ready.version()), UUID.randomUUID()), 200);
		var lease = jobs.claim(jobMapper.envelope(deleting.cleanup().dispatches().getFirst().id()), UUID.randomUUID()).lease();
		var forged = new JobModels.Lease(lease.event(), lease.workerId(), lease.generation(), lease.stepName(),
			json.writeValueAsString(Map.of("purpose", "CLEANUP", "asset_id", foreign.id(), "object_key", untouched.objectKey(), "owner_id", bob.id)), List.of());
		var result = json.readValue(handlers.cleanup(forged), Cleanup.class);
		assertThat(result.assetId()).isEqualTo(ready.id());
		assertThat(jobs.complete(lease, json.writeValueAsString(result))).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var unbound = jobs.submit(alice.id, UUID.randomUUID(), new JobModels.Spec("asset.cleanup", AssetService.CLEANUP_VERSION,
			forged.input(), List.of("asset.cleanup", AssetService.PURGE_STEP), 1));
		assertThatThrownBy(() -> new JobWorker(jobs, Map.of("asset.cleanup", handlers::cleanup), UUID.randomUUID(), json)
			.process(jobMapper.envelope(unbound.dispatches().getFirst().id()))).isInstanceOf(IllegalStateException.class)
			.hasMessage("Missing durable asset/job association");
		assertThat(mapper.row(bob.id, foreign.id())).isEqualTo(untouched);
		assertThat(bob.get(path(foreign, "original")).body()).isEqualTo(bytes);
		assertThat(s3.getObjectAsBytes(b -> b.bucket(settings.bucket()).key(untouched.objectKey())).asByteArray()).isEqualTo(bytes);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM asset_runs WHERE owner_id=? AND purpose='CLEANUP'", Integer.class, bob.id.toString())).isZero();
		var current = jobs.get(alice.id, unbound.id());
		jobs.cancel(alice.id, current.id(), current.version());
		startWorker();
		waitState(ready.id(), State.DELETED);
		assertThat(mapper.row(bob.id, foreign.id())).isEqualTo(untouched);
	}

	private String awaitRenderer() throws Exception {
		var found = new String[1];
		until(() -> {
			try {
				found[0] = control(List.of("docker", "--context", settings.dockerContext(), "ps", "--no-trunc",
					"--filter", "label=dev.offerflow.workspace=" + settings.workspaceId(), "--filter", "label=dev.offerflow.inspector",
					"--format", "{{.ID}}\t{{.Command}}")).lines().filter(line -> line.contains("pdftoppm"))
					.map(line -> line.split("\t", 2)[0]).findFirst().orElse("");
				return !found[0].isBlank();
			} catch (Exception failure) { throw new IllegalStateException(failure); }
		}, Duration.ofSeconds(20));
		assertThat(found[0]).matches("[a-f0-9]{64}");
		return found[0];
	}
	private void assertSpoolEmpty() throws Exception {
		try (var files = Files.walk(settings.spoolDirectory())) {
			assertThat(files.filter(path -> path.getFileName().toString().startsWith("asset-")).toList()).isEmpty();
		}
	}

	@Test void anIdleHttpBodyTimesOutAndReleasesItsPrivateSpoolSlot() throws Exception {
		var fresh = assets.initialize(alice.id, UUID.randomUUID(), new Initialize(alice.application, alice.interview,
			"idle.pdf", "application/pdf", Kind.PDF, 100));
		var token = alice.csrf();
		var cookies = alice.cookies.getCookieStore().getCookies().stream().map(cookie -> cookie.getName() + "=" + cookie.getValue())
			.collect(java.util.stream.Collectors.joining("; "));
		long started = System.nanoTime();
		try (var socket = new Socket("127.0.0.1", port)) {
			socket.setSoTimeout(25_000);
			var headers = "PUT " + path(fresh, "content") + "?version=0 HTTP/1.1\r\nHost: 127.0.0.1:" + port
				+ "\r\nContent-Type: application/octet-stream\r\nContent-Length: 100\r\nX-Expected-User: " + alice.id
				+ "\r\nX-CSRF-TOKEN: " + token + "\r\nCookie: " + cookies + "\r\nConnection: close\r\n\r\n%";
			socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
			socket.getOutputStream().flush();
			socket.getInputStream().readNBytes(1);
		}
		var millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
		assertThat(millis).isLessThan(25_000);
		until(() -> assets.get(alice.id, fresh.id()).state() == State.UPLOAD_FAILED, Duration.ofSeconds(5));
		assertThat(assets.get(alice.id, fresh.id()).uploadFailure()).isEqualTo(UploadFailure.READ_FAILED);
		assertThat(assets.get(alice.id, fresh.id()).canRecoverUpload()).isFalse();
		var healthy = upload("after-idle.pdf", SyntheticAssets.pdf(1, false, 1));
		assertThat(healthy.state()).isEqualTo(State.WAITING_CONFIRMATION);
		Files.writeString(evidence.resolve("http-idle-bound.json"), json.writeValueAsString(Map.of("elapsed_ms", millis,
			"upper_bound_ms", 25_000, "terminal_upload_state", "UPLOAD_FAILED", "subsequent_upload", "WAITING_CONFIRMATION")));
	}

	@Test void currentAccessRechecksTheEntireOriginalRatherThanTrustingItsHeadMetadata() throws Exception {
		var bytes = SyntheticAssets.pdf(1, false, 1);
		var queued = queue("immutable.pdf", bytes);
		startWorker();
		var ready = waitState(queued.id(), State.READY);
		var row = mapper.row(alice.id, ready.id());
		var replaced = bytes.clone(); replaced[replaced.length - 8] ^= 1;
		s3.putObject(b -> b.bucket(settings.bucket()).key(row.objectKey()).metadata(Map.of("sha256", row.sha256())),
			RequestBody.fromBytes(replaced));
		var response = alice.get(path(ready, "original"));
		assertStatus(response, 409);
		assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("ORIGINAL_CHANGED");
	}

	@Test void aLateConditionalUploadCannotReplaceThePermanentEmptyDeletionBarrier() throws Exception {
		var bytes = new byte[2_000_000];
		var fresh = assets.initialize(alice.id, UUID.randomUUID(), new Initialize(alice.application, alice.interview,
			"late.wav", "audio/wav", Kind.AUDIO, bytes.length));
		var receiving = assets.beginUpload(alice.id, fresh.id(), 0);
		var digest = new Digest(SyntheticAssets.sha256(bytes), bytes.length);
		var staged = assets.stageUpload(alice.id, fresh.id(), receiving.uploadToken(), digest);
		var reading = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var transport = UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(5)).socketTimeout(Duration.ofSeconds(30)).build();
		var requests = new java.util.concurrent.atomic.AtomicInteger();
		var forwardedAtGate = new java.util.concurrent.atomic.AtomicLong();
		var gated = new SdkHttpClient() {
			@Override public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
				assertThat(request.httpRequest().method()).isEqualTo(SdkHttpMethod.PUT);
				requests.incrementAndGet();
				var source = request.contentStreamProvider().orElseThrow();
				var next = HttpExecuteRequest.builder().request(request.httpRequest()).contentStreamProvider(() -> new InputStream() {
					final InputStream input = source.newStream();
					long offset;
					@Override public int read() throws IOException { byte[] one = new byte[1]; return read(one, 0, 1) == -1 ? -1 : one[0] & 255; }
					@Override public int read(byte[] into, int start, int count) throws IOException {
						if (offset >= 1_000_000) {
							forwardedAtGate.compareAndSet(0, offset);
							reading.countDown();
							try { if (!release.await(20, TimeUnit.SECONDS)) throw new IOException("Synthetic body gate timed out"); }
							catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new IOException(stopped); }
						}
						int length = input.read(into, start, offset < 1_000_000 ? (int) Math.min(count, 1_000_000 - offset) : count);
						if (length > 0) offset += length;
						return length;
					}
					@Override public void close() throws IOException { input.close(); }
				});
				request.metricCollector().ifPresent(next::metricCollector);
				return transport.prepareRequest(next.build());
			}
			@Override public void close() { transport.close(); }
		};
		var file = evidence.resolve("late.wav");
		Files.write(file, bytes);
		try (gated; var client = S3Client.builder().endpointOverride(settings.endpoint()).region(Region.US_EAST_1).forcePathStyle(true)
				.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(settings.accessKey(), settings.secretKey())))
				.httpClient(gated).overrideConfiguration(b -> b.retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())).build();
				var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var late = executor.submit(() -> catchThrowable(() -> client.putObject(PutObjectRequest.builder()
				.bucket(settings.bucket()).key(staged.objectKey()).ifNoneMatch("*").contentLength((long) bytes.length)
				.metadata(Map.of("sha256", digest.sha256())).build(), RequestBody.fromFile(file))));
			Future<State> cleanup = null;
			boolean barrierBeforeRelease = false;
			try {
				assertThat(reading.await(15, TimeUnit.SECONDS)).isTrue();
				var deleting = assets.delete(alice.id, fresh.id(), UUID.randomUUID(), new VersionInput(staged.version()));
				cleanup = executor.submit(() -> { execute(deleting.cleanup()); return assets.get(alice.id, fresh.id()).state(); });
				try {
					assertThat(cleanup.get(2, TimeUnit.SECONDS)).isEqualTo(State.DELETED);
					barrierBeforeRelease = true;
				} catch (TimeoutException serialized) {
					assertThat(assets.get(alice.id, fresh.id()).canDownload()).isFalse();
				}
			} finally { release.countDown(); }
			var outcome = late.get(20, TimeUnit.SECONDS);
			if (barrierBeforeRelease || outcome != null) {
				assertThat(outcome).isInstanceOfSatisfying(S3Exception.class, failure -> assertThat(failure.statusCode()).isIn(409, 412));
			}
			assertThat(cleanup.get(20, TimeUnit.SECONDS)).isEqualTo(State.DELETED);
			assertThat(requests.get()).isEqualTo(1);
			assertThat(forwardedAtGate.get()).isEqualTo(1_000_000);
			Files.writeString(evidence.resolve("in-flight-conditional-write.json"), json.writeValueAsString(Map.of(
				"gate", "URLConnection request body after SDK signing", "transport_requests", requests.get(),
				"body_bytes_forwarded_before_gate", forwardedAtGate.get(), "source_bytes", bytes.length,
				"barrier_completed_before_release", barrierBeforeRelease,
				"late_response", outcome instanceof S3Exception error ? error.statusCode() : 200,
				"final_state", "DELETED")));
		}
		var proof = s3.headObject(b -> b.bucket(settings.bucket()).key(staged.objectKey()));
		assertThat(proof.contentLength()).isZero();
		assertThat(proof.metadata()).containsEntry("offerflow-deleted", "permanent-empty-v1");
		assets.recordStored(alice.id, fresh.id(), receiving.uploadToken(), digest);
		assertThat(assets.get(alice.id, fresh.id()).state()).isEqualTo(State.DELETED);
		assertStatus(alice.get("/api/assets/" + fresh.id() + "/original"), 409);
	}

	@Test void aLostReceiptCanBeReconciledWithoutResendingTheObject() throws Exception {
		var bytes = SyntheticAssets.pdf(1, false, 1);
		var fresh = assets.initialize(alice.id, UUID.randomUUID(), new Initialize(alice.application, alice.interview,
			"receipt.pdf", null, Kind.PDF, bytes.length));
		var receiving = assets.beginUpload(alice.id, fresh.id(), fresh.version());
		var staged = assets.stageUpload(alice.id, fresh.id(), receiving.uploadToken(), new Digest(SyntheticAssets.sha256(bytes), bytes.length));
		s3.putObject(b -> b.bucket(settings.bucket()).key(staged.objectKey()).ifNoneMatch("*").metadata(Map.of("sha256", staged.sha256())),
			RequestBody.fromBytes(bytes));
		var unknown = assets.recordUploadFailure(alice.id, fresh.id(), receiving.uploadToken(), UploadFailure.REMOTE_UNKNOWN);
		var recovered = view(alice.write("POST", path(unknown, "recover-upload"), new VersionInput(unknown.version()), null), 200);
		assertThat(recovered.state()).isEqualTo(State.WAITING_CONFIRMATION);
		assertThat(recovered.canDownload()).isFalse();
		var queued = view(alice.write("POST", path(recovered, "complete"), new VersionInput(recovered.version()), UUID.randomUUID()), 200);
		startWorker();
		waitState(queued.id(), State.READY);
	}

	@Test void realStorageFailureExhaustsThePersistentBudgetAndExplicitRecoveryRetainsHistory() throws Exception {
		var stored = upload("outage.pdf", SyntheticAssets.pdf(1, false, 1));
		startWorker();
		var container = ownedStorage();
		control(List.of("docker", "--context", settings.dockerContext(), "stop", "--time", "5", container));
		View failed;
		try {
			var queued = view(alice.write("POST", path(stored, "complete"), new VersionInput(stored.version()), UUID.randomUUID()), 200);
			for (int attempt = 1; attempt <= 2; attempt++) {
				var retry = waitState(queued.id(), State.RETRY_WAIT);
				assertThat(retry.verification().steps().getFirst().attempt()).isEqualTo(attempt);
				db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", retry.verification().id().toString());
				db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", retry.verification().id().toString());
				final int completed = attempt;
				until(() -> assets.get(alice.id, queued.id()).verification().steps().getFirst().attempt() > completed, Duration.ofSeconds(20));
			}
			failed = waitState(queued.id(), State.FAILED);
			assertThat(failed.canRetry()).isTrue();
			assertThat(failed.verification().steps().getFirst().attempt()).isEqualTo(3);
		} finally {
			control(List.of("docker", "--context", settings.dockerContext(), "start", container));
			untilStorageReady();
		}
		var resumed = view(alice.write("POST", path(failed, "retry"), new VersionInput(failed.version()), UUID.randomUUID()), 200);
		assertThat(resumed.verification().id()).isNotEqualTo(failed.verification().id());
		assertThat(jobs.get(alice.id, failed.verification().id()).state()).isEqualTo(JobModels.JobState.FAILED);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM asset_runs WHERE asset_id=?", Integer.class, failed.id().toString())).isEqualTo(2);
		var ready = waitState(failed.id(), State.READY);
		control(List.of("docker", "--context", settings.dockerContext(), "stop", "--time", "5", container));
		View deleteFailed;
		try {
			var deleting = view(alice.write("POST", path(ready, "delete"), new VersionInput(ready.version()), UUID.randomUUID()), 200);
			assertStatus(alice.get(path(ready, "original")), 409);
			for (int attempt = 1; attempt <= 2; attempt++) {
				until(() -> assets.get(alice.id, deleting.id()).cleanup().state() == JobModels.JobState.RETRY_WAIT, Duration.ofSeconds(20));
				var retry = assets.get(alice.id, deleting.id()).cleanup();
				assertThat(retry.steps().getFirst().attempt()).isEqualTo(attempt);
				db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", retry.id().toString());
				db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", retry.id().toString());
				final int completed = attempt;
				until(() -> assets.get(alice.id, deleting.id()).cleanup().steps().getFirst().attempt() > completed, Duration.ofSeconds(20));
			}
			deleteFailed = waitState(ready.id(), State.DELETE_FAILED);
			assertThat(deleteFailed.canRetry()).isTrue();
			assertThat(deleteFailed.canDownload()).isFalse();
			assertThat(deleteFailed.cleanup().steps().getFirst().attempt()).isEqualTo(3);
		} finally {
			control(List.of("docker", "--context", settings.dockerContext(), "start", container));
			untilStorageReady();
		}
		var retried = view(alice.write("POST", path(deleteFailed, "retry"), new VersionInput(deleteFailed.version()), UUID.randomUUID()), 200);
		assertThat(retried.cleanup().id()).isNotEqualTo(deleteFailed.cleanup().id());
		assertThat(jobs.get(alice.id, deleteFailed.cleanup().id()).state()).isEqualTo(JobModels.JobState.FAILED);
		stopWorker();
		startWorker();
		waitState(ready.id(), State.DELETED);
		assertThat(s3.headObject(b -> b.bucket(settings.bucket()).key(mapper.row(alice.id, ready.id()).objectKey())).contentLength()).isZero();
	}

	@Test void theProductionScannerCleansAbandonedUploadsWithoutACompletionNotification() throws Exception {
		var stored = upload("abandoned.png", SyntheticAssets.image("png", 24, 16));
		db.update("UPDATE assets SET created_at=UTC_TIMESTAMP(6)-INTERVAL 2 HOUR,upload_expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE id=?", stored.id().toString());
		assertThat(assets.get(alice.id, stored.id()).state()).isEqualTo(State.UPLOAD_EXPIRED);
		startWorker();
		waitState(stored.id(), State.DELETED);
		assertThat(s3.headObject(b -> b.bucket(settings.bucket()).key(mapper.row(alice.id, stored.id()).objectKey())).contentLength()).isZero();
	}

	@Test void killedWorkerRestartsFromTheDurableLeaseWithIsolatedInspectorLimits() throws Exception {
		var queued = queue("restart.pdf", SyntheticAssets.pdf(100, false, 1200));
		startWorker();
		until(() -> assets.get(alice.id, queued.id()).state() == State.VERIFYING, Duration.ofSeconds(15));
		var names = new String[1];
		until(() -> {
			try {
				names[0] = control(List.of("docker", "--context", settings.dockerContext(), "ps", "--no-trunc",
					"--filter", "label=dev.offerflow.workspace=" + settings.workspaceId(),
					"--filter", "label=dev.offerflow.inspector", "--format", "{{.Names}}\t{{.Command}}")).lines()
					.filter(line -> line.contains("pdftoppm")).map(line -> line.split("\t", 2)[0]).findFirst().orElse("");
				return !names[0].isBlank();
			} catch (Exception failure) { throw new IllegalStateException(failure); }
		}, Duration.ofSeconds(15));
		var container = names[0];
		var configuration = json.readTree(control(List.of("docker", "--context", settings.dockerContext(), "inspect",
			container, "--format", "{\"host\":{{json .HostConfig}},\"config\":{{json .Config}},\"mounts\":{{json .Mounts}}}")));
		var inspected = configuration.get("host");
		assertThat(inspected.get("NetworkMode").asString()).isEqualTo("none");
		assertThat(inspected.get("ReadonlyRootfs").asBoolean()).isTrue();
		assertThat(inspected.get("Memory").asLong()).isEqualTo(512L * 1024 * 1024);
		assertThat(inspected.get("NanoCpus").asLong()).isEqualTo(1_000_000_000L);
		assertThat(inspected.get("PidsLimit").asLong()).isEqualTo(64);
		assertThat(inspected.get("CapDrop").toString()).contains("ALL");
		assertThat(inspected.get("SecurityOpt").toString()).contains("no-new-privileges");
		assertThat(configuration.get("config").get("Env").toString()).doesNotContain("OFFERFLOW_", "RUSTFS_", "PASSWORD", "SECRET_KEY");
		assertThat(configuration.get("config").get("User").asString()).doesNotStartWith("0:");
		assertThat(configuration.get("mounts").get(0).get("RW").asBoolean()).isFalse();
		Files.writeString(evidence.resolve("inspector-limits.json"), json.writeValueAsString(Map.of("network", "none",
			"read_only", true, "memory_bytes", 536870912, "cpus", 1, "pids", 64, "caps_dropped", "ALL", "no_new_privileges", true)));
		var firstJob = assets.get(alice.id, queued.id()).verification();
		assertThat(firstJob.state()).isEqualTo(JobModels.JobState.RUNNING);
		worker.destroyForcibly(); assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue(); recordWorker();
		control(List.of("docker", "--context", settings.dockerContext(), "rm", "-f", container));
		worker = null;
		db.update("UPDATE job_steps SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RUNNING'", firstJob.id().toString());
		startWorker();
		var ready = waitState(queued.id(), State.READY);
		assertThat(ready.media().pages()).isEqualTo(100);
		assertThat(ready.verification().id()).isEqualTo(firstJob.id());
		assertThat(ready.verification().steps().getFirst().attempt()).isEqualTo(2);
		assertThat(jobMapper.steps(alice.id, firstJob.id()).getFirst().generation()).isEqualTo(2);
		assertThat(ready.verification().steps().getFirst().resultId()).isNotNull();
	}

	private void execute(JobModels.JobView job) {
		var worker = new JobWorker(jobs, Map.of("asset.verify", handlers::verify, "asset.cleanup", handlers::cleanup,
			AssetService.PURGE_STEP, handlers::purge), UUID.randomUUID(), json);
		assertThat(worker.process(jobMapper.envelope(job.dispatches().getFirst().id())).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		if (job.operation().equals("asset.cleanup")) {
			var current = jobs.get(alice.id, job.id());
			var step = current.steps().get(1);
			var event = current.dispatches().stream().filter(item -> item.stepId().equals(step.id())).findFirst().orElseThrow();
			assertThat(worker.process(jobMapper.envelope(event.id())).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		}
	}
	private View upload(String name, byte[] bytes) throws Exception {
		var format = UploadPolicy.extension(name);
		var fresh = view(alice.write("POST", "/api/assets", new Initialize(alice.application, alice.interview,
			name, format.contentType(), format.kind(), bytes.length), UUID.randomUUID()), 201);
		return view(alice.upload(fresh, bytes), 200);
	}
	private View queue(String name, byte[] bytes) throws Exception {
		var stored = upload(name, bytes);
		return view(alice.write("POST", path(stored, "complete"), new VersionInput(stored.version()), UUID.randomUUID()), 200);
	}
	private View waitState(UUID id, State expected) throws Exception {
		until(() -> assets.get(alice.id, id).state() == expected, Duration.ofSeconds(110));
		return view(alice.get("/api/assets/" + id), 200);
	}
	private static void until(BooleanSupplier ready, Duration timeout) throws Exception {
		long end = System.nanoTime() + timeout.toNanos();
		while (!ready.getAsBoolean()) {
			if (System.nanoTime() >= end) throw new AssertionError("Timed out waiting for a real asset state");
			Thread.sleep(100);
		}
	}
	private static String path(View asset, String action) { return "/api/assets/" + asset.id() + "/" + action; }
	private View view(HttpResponse<byte[]> response, int status) {
		assertStatus(response, status); return json.readValue(response.body(), View.class);
	}
	private static void assertStatus(HttpResponse<byte[]> response, int status) { assertThat(response.statusCode()).isEqualTo(status); }
	private com.rabbitmq.client.Connection broker() throws Exception {
		var factory = new com.rabbitmq.client.ConnectionFactory();
		factory.setHost(rabbit.host()); factory.setPort(rabbit.port()); factory.setUsername(rabbit.username());
		factory.setPassword(rabbit.password()); factory.setVirtualHost(rabbit.virtualHost()); factory.setAutomaticRecoveryEnabled(false);
		return factory.newConnection("offerflow-assets-integration");
	}
	private void startWorker() throws Exception {
		assertThat(worker).isNull();
		var classpath = System.getProperty("surefire.test.class.path");
		assertThat(classpath).isNotBlank();
		workerLog = evidence.resolve("production-worker-" + (++workerNumber) + ".log");
		var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(), "-cp", classpath,
			dev.offerflow.OfferFlowApplication.class.getName(), "--worker", "--spring.profiles.active=integration",
			"--offerflow.rabbit.exchange=" + rabbit.exchange(), "--offerflow.rabbit.queue=" + rabbit.queue(),
			"--offerflow.rabbit.routing-key=" + rabbit.routingKey());
		worker = builder.redirectErrorStream(true).redirectOutput(workerLog.toFile()).start();
		until(() -> {
			assertThat(worker.isAlive()).as("Production worker exited; inspect %s", workerLog).isTrue();
			try { return Files.readString(workerLog).contains("\"event\":\"job_runtime_ready\""); }
			catch (IOException failure) { throw new IllegalStateException(failure); }
		}, Duration.ofSeconds(35));
		routesCreated = true;
	}
	private void recordWorker() throws IOException {
		Files.writeString(Path.of(workerLog + ".json"), json.writeValueAsString(Map.of("main", "dev.offerflow.OfferFlowApplication --worker",
			"pid", worker.pid(), "parent_pid", ProcessHandle.current().pid(), "exit_code", worker.exitValue(), "synthetic_handlers", false)));
	}
	private void stopWorker() throws Exception {
		if (worker == null) return;
		worker.destroy();
		if (!worker.waitFor(10, TimeUnit.SECONDS)) worker.destroyForcibly();
		assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue();
		recordWorker(); worker = null;
	}
	private String ownedStorage() throws Exception {
		return dev.offerflow.evals.EvaluationScope.container("STORAGE", settings.dockerContext());
	}
	private void untilStorageReady() throws Exception {
		until(() -> {
			try { s3.headBucket(b -> b.bucket(settings.bucket())); return true; }
			catch (software.amazon.awssdk.core.exception.SdkException unavailable) { return false; }
		}, Duration.ofSeconds(35));
	}
	private byte[] convertAudio(String format) throws Exception {
		assertThat(format).isIn("mp3", "m4a");
		var uid = Files.getAttribute(evidence, "unix:uid");
		var gid = Files.getAttribute(evidence, "unix:gid");
		control(List.of("docker", "--context", settings.dockerContext(), "run", "--rm", "--pull=never", "--network", "none",
			"--label", "dev.offerflow.workspace=" + settings.workspaceId(),
			"--label", "dev.offerflow.eval.run=" + System.getenv("OFFERFLOW_EVAL_RUN_ID"),
			"--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--user", uid + ":" + gid,
			"--memory", "512m", "--cpus", "1", "--pids-limit", "64", "--mount", "type=bind,source=" + evidence + ",target=/work",
			settings.inspectorImage(), "timeout", "--signal=KILL", "40", "ffmpeg", "-v", "error", "-nostdin", "-y", "-i", "/work/synthetic.wav",
			"-map", "0:a:0", "-c:a", format.equals("mp3") ? "libmp3lame" : "aac", "/work/synthetic." + format));
		return Files.readAllBytes(evidence.resolve("synthetic." + format));
	}
	private static String control(List<String> command) throws Exception {
		var process = new ProcessBuilder(command).redirectErrorStream(true).start();
		try {
			assertThat(process.waitFor(45, TimeUnit.SECONDS)).as("Bounded local infrastructure command").isTrue();
			var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			assertThat(process.exitValue()).as("Local infrastructure command: %s", output).isZero();
			return output;
		} finally {
			if (process.isAlive()) {
				process.destroyForcibly();
				assertThat(process.waitFor(5, TimeUnit.SECONDS)).as("Local infrastructure client termination").isTrue();
			}
		}
	}
	private final class Client {
		final UUID id = UUID.randomUUID();
		final UUID application = UUID.randomUUID();
		final UUID interview = UUID.randomUUID();
		final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
		final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies)
			.connectTimeout(Duration.ofSeconds(5)).build();
		Client() throws Exception {
			var username = "asset-" + id;
			var password = UUID.randomUUID().toString();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic assets','UTC',UTC_TIMESTAMP(6))",
				id.toString(), username, passwords.encode(password));
			db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Synthetic assets','Synthetic role','INTERVIEWING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
				application.toString(), id.toString());
			db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Synthetic round','COMPLETED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
				interview.toString(), id.toString(), application.toString());
			var token = csrf();
			assertStatus(send("POST", "/api/auth/login", ("username=" + username + "&password=" + password).getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/x-www-form-urlencoded", "X-CSRF-TOKEN", token)), 200);
		}
		String csrf() throws Exception {
			var response = send("GET", "/api/auth/csrf", null, Map.of());
			assertStatus(response, 200); return json.readTree(response.body()).get("token").asString();
		}
		HttpResponse<byte[]> get(String path) throws Exception { return send("GET", path, null, Map.of("X-Expected-User", id.toString())); }
		HttpResponse<byte[]> write(String method, String path, Object input, UUID key) throws Exception {
			var headers = new HashMap<>(Map.of("Content-Type", "application/json", "X-CSRF-TOKEN", csrf(), "X-Expected-User", id.toString()));
			if (key != null) headers.put("Idempotency-Key", key.toString());
			return send(method, path, json.writeValueAsBytes(input), headers);
		}
		HttpResponse<byte[]> upload(View asset, byte[] bytes) throws Exception {
			return send("PUT", path(asset, "content") + "?version=" + asset.version(), bytes,
				Map.of("Content-Type", "application/octet-stream", "X-CSRF-TOKEN", csrf(), "X-Expected-User", id.toString()));
		}
		HttpResponse<byte[]> uploadFile(View asset, Path file) throws Exception {
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path(asset, "content") + "?version=" + asset.version()))
				.timeout(Duration.ofSeconds(150)).header("Content-Type", "application/octet-stream")
				.header("X-CSRF-TOKEN", csrf()).header("X-Expected-User", id.toString())
				.PUT(HttpRequest.BodyPublishers.ofFile(file)).build();
			return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
		}
		HttpResponse<byte[]> send(String method, String path, byte[] body, Map<String, String> headers) throws Exception {
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(150))
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
			headers.forEach(request::header);
			return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
		}
	}
}
