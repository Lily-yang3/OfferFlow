package dev.offerflow.agents;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.sql.Connection;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.*;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.jobs.*;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.agents.AnalysisEvents.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** Real isolated MySQL/HTTP/SSE; source verification, retention ageing and timing gates are explicit fixtures. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false"})
@ActiveProfiles("integration")
class AnalysisEventsIT extends AgentIntegrationSupport {
	@MockitoSpyBean AnalysisEvents events;
	@Autowired AnalysisEventMapper eventMapper;
	@Autowired AgentReadAccess access;
	@Autowired HikariDataSource pool;
	@Autowired MeterRegistry metrics;
	@MockitoSpyBean AgentSources readableSources;
	final List<HttpResponse<InputStream>> streams = new ArrayList<>();

	@AfterEach void closeStreams() throws Exception {
		for (var stream : streams) stream.body().close();
		await(() -> activeStreams() == 0, 25);
		streams.clear();
	}

	@Test void snapshotToSubscribeRaceReplaysOnlyRealCommittedAllowlistedEventsWithoutBusinessWrites() throws Exception {
		var queued = submit(sample(alice), Scenario.SUCCESS);
		var snapshot = parsed(alice.get("/api/analyses/" + queued.id()), 200);
		var done = execute(queued);
		var before = counts();
		var history = history(snapshot.id(), snapshot.eventCursor());
		assertThat(history).isNotEmpty();
		assertThat(history.getFirst().sequence()).isEqualTo(Long.toString(Long.parseLong(snapshot.eventCursor()) + 1));
		assertThat(history).extracting(Event::phase).contains(Phase.JOB_RUNNING, Phase.MODEL_STARTED, Phase.TOOL_COMPLETED, Phase.JOB_COMPLETED);
		var stream = open(alice, done.id(), snapshot.eventCursor(), alice.id.toString());
		assertThat(stream.statusCode()).isEqualTo(200);
		var text = drain(stream);
		assertThat(text).contains("event: ready", "event: phase", "\"reason\":\"TERMINAL\"")
			.doesNotContain("content_json", "report", "arguments", "summary", "Synthetic", "goal", "password");
		var sequences = new ArrayList<String>();
		for (var frame : text.split("\n\n")) {
			if (!frame.contains("event: phase")) continue;
			var data = Arrays.stream(frame.split("\n")).filter(line -> line.startsWith("data: ")).findFirst().orElseThrow().substring(6);
			var node = json.readTree(data);
			assertThat(node.propertyNames()).containsExactlyInAnyOrder("run_id", "sequence", "phase", "run_version", "job_version",
				"execution_sequence", "input_revision", "action_sequence", "created_at");
			sequences.add(node.get("sequence").asString());
		}
		assertThat(sequences).containsExactlyElementsOf(history.stream().map(Event::sequence).toList());
		assertThat(counts()).isEqualTo(before);
		status(bob.get("/api/analyses/" + done.id() + "/events?after=0"), 404);
		assertThat(open(bob, done.id(), "0", bob.id.toString()).statusCode()).isEqualTo(404);
		assertThat(open(alice, done.id(), "0", bob.id.toString()).statusCode()).isEqualTo(401);
		assertThat(open(alice, done.id(), "0", null).statusCode()).isEqualTo(400);
		for (var cursor : List.of("-1", "01", "9223372036854775808")) {
			var response = alice.get("/api/analyses/" + done.id() + "/events?after=" + cursor);
			status(response, 400);
			assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("INVALID_EVENT_CURSOR");
		}
		var ahead = alice.get("/api/analyses/" + done.id() + "/events?after=9223372036854775807");
		status(ahead, 409);
		assertThat(json.readTree(ahead.body()).get("code").asString()).isEqualTo("EVENT_CURSOR_AHEAD");
		record("t21-snapshot-subscribe-race", Map.of("snapshot_cursor", snapshot.eventCursor(), "final_cursor", done.eventCursor(),
			"history", history, "stream", text, "counts_unchanged", before));
	}

	@Test void snapshotAndCursorStayInOneRepeatableReadWhenWriterCommitsBetweenThem() throws Exception {
		var queued = submit(sample(alice), Scenario.SUCCESS);
		var before = agents.get(alice.id, queued.id());
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var once = new AtomicBoolean();
		doAnswer(call -> {
			var row = (Row) call.getArgument(0);
			if (row.id().equals(queued.id()) && TransactionSynchronizationManager.isCurrentTransactionReadOnly()
					&& once.compareAndSet(false, true)) {
				assertThat(db.queryForObject("SELECT @@transaction_isolation", String.class)).isEqualTo("REPEATABLE-READ");
				entered.countDown();
				assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
			}
			return call.callRealMethod();
		}).when(readableSources).readable(any());
		try (var readers = Executors.newSingleThreadExecutor()) {
			var pending = readers.submit(() -> alice.get("/api/analyses/" + queued.id()));
			try {
				assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
				claim(queued);
			} finally { release.countDown(); }
			var raced = parsed(pending.get(10, TimeUnit.SECONDS), 200);
			assertThat(raced.state()).isEqualTo(State.QUEUED);
			assertThat(raced.eventCursor()).isEqualTo(before.eventCursor());
			assertThat(events.read(alice.id, queued.id(), raced.eventCursor()).events()).extracting(Event::phase).containsExactly(Phase.JOB_RUNNING);
			record("t21-snapshot-cursor-interleaving", Map.of("old_snapshot", raced, "current_snapshot", agents.get(alice.id, queued.id()),
				"injection", "Latch after first business row read, before event cursor read; writer really committed on another connection."));
		}
	}

	@Test void cursorIsUnlockedUntilWholeOuterTransactionFinishesAndRollbackIncludesEvents() throws Exception {
		var queued = submit(sample(alice), Scenario.SUCCESS);
		var before = agents.get(alice.id, queued.id());
		var template = new TransactionTemplate(transactions);
		var reached = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var executor = Executors.newSingleThreadExecutor()) {
			var writer = executor.submit(() -> template.execute(status -> {
				jobs.claim(event(queued), UUID.randomUUID());
				reached.countDown();
				try { assertThat(release.await(10, TimeUnit.SECONDS)).isTrue(); }
				catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
				mapper.lock(alice.id, queued.id());
				mapper.problem(alice.id, queued.id(), Problem.EXECUTION_FAILED, jobMapper.now());
				events.record(alice.id, queued.id(), Phase.PROBLEM_RECORDED);
				status.setRollbackOnly();
				return null;
			}));
			try {
				assertThat(reached.await(10, TimeUnit.SECONDS)).isTrue();
				var started = System.nanoTime();
				template.executeWithoutResult(status -> assertThat(eventMapper.lock(alice.id, queued.id())).isEqualTo(Long.parseLong(before.eventCursor())));
				assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
				assertThat(events.read(alice.id, queued.id(), before.eventCursor()).events()).isEmpty();
			} finally { release.countDown(); }
			writer.get(10, TimeUnit.SECONDS);
		}
		assertThat(agents.get(alice.id, queued.id())).isEqualTo(before);
		template.executeWithoutResult(status -> {
			jobs.claim(event(queued), UUID.randomUUID());
			mapper.lock(alice.id, queued.id());
			mapper.problem(alice.id, queued.id(), Problem.EXECUTION_FAILED, jobMapper.now());
			events.record(alice.id, queued.id(), Phase.PROBLEM_RECORDED);
		});
		var committed = events.read(alice.id, queued.id(), before.eventCursor()).events();
		assertThat(committed).extracting(Event::phase).containsExactly(Phase.JOB_RUNNING, Phase.PROBLEM_RECORDED);
		assertThat(committed.getFirst().runVersion()).isEqualTo(before.version());
		assertThat(committed.getLast().runVersion()).isEqualTo(before.version() + 1);
		record("t21-outer-commit-order", Map.of("captured_phases", committed, "cursor_available_before_outer_business_lock", true, "rollback_atomic", true));
	}

	@Test void retentionInteriorGapsAndFreshServiceInstanceUseDurableSequenceRatherThanFabricatedHistory() throws Exception {
		var queued = submit(sample(alice), Scenario.SUCCESS);
		var template = new TransactionTemplate(transactions);
		for (var index = 0; index < 140; index++) template.executeWithoutResult(status -> {
			mapper.lock(alice.id, queued.id());
			mapper.problem(alice.id, queued.id(), Problem.EXECUTION_FAILED, jobMapper.now());
			events.record(alice.id, queued.id(), Phase.PROBLEM_RECORDED);
		});
		var latest = agents.get(alice.id, queued.id()).eventCursor();
		var first = Long.parseLong(latest) - 128;
		assertThat(db.queryForObject("SELECT COUNT(*) FROM analysis_events WHERE owner_id=? AND run_id=?", Long.class,
			alice.id.toString(), queued.id().toString())).isEqualTo(128);
		code(() -> events.read(alice.id, queued.id(), "0"), "EVENT_HISTORY_GAP");
		assertThat(history(queued.id(), Long.toString(first))).hasSize(128);
		var recreated = new AnalysisEvents(eventMapper, mapper, access, jobMapper);
		var reread = template.execute(status -> recreated.read(alice.id, queued.id(), Long.toString(first)));
		assertThat(reread).isEqualTo(events.read(alice.id, queued.id(), Long.toString(first)));
		db.update("DELETE FROM analysis_events WHERE owner_id=? AND run_id=? AND sequence=?", alice.id.toString(), queued.id().toString(), first + 2);
		code(() -> events.read(alice.id, queued.id(), Long.toString(first)), "EVENT_HISTORY_GAP");
		db.update("UPDATE analysis_events SET created_at=UTC_TIMESTAMP(6)-INTERVAL 25 HOUR WHERE owner_id=? AND run_id=?",
			alice.id.toString(), queued.id().toString());
		code(() -> events.read(alice.id, queued.id(), Long.toString(Long.parseLong(latest) - 1)), "EVENT_HISTORY_GAP");
		assertThat(events.read(alice.id, queued.id(), latest).events()).isEmpty();
		record("t21-retention", Map.of("latest", latest, "retained_before_injection", 128,
			"fixture", "140 real versioned problem transactions; explicit owned-row interior deletion and 25-hour timestamp ageing; service object recreation, not JVM restart."));
	}

	@Test void twelveIdleHttpStreamsDoNotHoldDefaultPoolAndDisconnectReleasesThem() throws Exception {
		var third = new Client();
		for (var client : List.of(alice, bob, third)) {
			var selected = sample(client);
			var run = agents.create(client.id, UUID.randomUUID(), request(client, selected, Scenario.SUCCESS));
			var cursor = agents.get(client.id, run.id()).eventCursor();
			for (var index = 0; index < 4; index++) assertThat(open(client, run.id(), cursor, client.id.toString()).statusCode()).isEqualTo(200);
		}
		assertThat(pool.getMaximumPoolSize()).isEqualTo(8);
		assertThat(pool.getConnectionTimeout()).isEqualTo(5000);
		assertThat(activeStreams()).isEqualTo(12);
		var started = System.nanoTime();
		status(alice.get("/api/applications/" + alice.application), 200);
		var elapsed = Duration.ofNanos(System.nanoTime() - started).toMillis();
		assertThat(elapsed).isLessThan(5000);
		var borrowed = new ArrayList<Connection>();
		try {
			for (var index = 0; index < 8; index++) borrowed.add(pool.getConnection());
			assertThat(borrowed).hasSize(8);
		} finally { for (var connection : borrowed) connection.close(); }
		for (var stream : streams) stream.body().close();
		var disconnected = System.nanoTime();
		await(() -> activeStreams() == 0, 25);
		await(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0, 5);
		assertThat(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()).isZero();
		record("t21-idle-pool", Map.of("idle_streams", 12, "maximum_pool", 8, "connection_timeout_ms", 5000,
			"owned_http_elapsed_ms", elapsed, "all_eight_connections_borrowed", true, "streams_after_disconnect", activeStreams(),
			"disconnect_release_ms", Duration.ofNanos(System.nanoTime() - disconnected).toMillis()));
	}

	@ParameterizedTest @ValueSource(strings = {"logout", "account-switch", "tombstone"})
	void subscriptionsRevokeOnLiveSessionOrSourceChange(String change) throws Exception {
		var sample = sample(alice);
		var queued = submit(sample, Scenario.SUCCESS);
		var snapshot = agents.get(alice.id, queued.id());
		var stream = open(alice, queued.id(), snapshot.eventCursor(), alice.id.toString());
		assertThat(stream.statusCode()).isEqualTo(200);
		if (change.equals("logout")) status(alice.send("POST", "/api/auth/logout", null, Map.of(
			"X-Expected-User", alice.id.toString(), "X-CSRF-TOKEN", alice.csrf())), 204);
		else if (change.equals("account-switch")) {
			var password = UUID.randomUUID().toString();
			db.update("UPDATE users SET password_hash=? WHERE id=?", passwords.encode(password), bob.id.toString());
			status(alice.send("POST", "/api/auth/login", ("username=agent-" + bob.id + "&password=" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/x-www-form-urlencoded", "X-CSRF-TOKEN", alice.csrf())), 200);
		} else assets.delete(alice.id, sample.asset().id(), UUID.randomUUID(), new AssetModels.VersionInput(sample.asset().version()));
		var text = drain(stream);
		assertThat(text).contains("event: revoked").doesNotContain("event: phase");
		assertThat(text).contains(change.equals("tombstone") ? "NOT_FOUND" : change.equals("account-switch") ? "SESSION_CHANGED" : "UNAUTHENTICATED");
		if (change.equals("tombstone")) {
			new TransactionTemplate(transactions).executeWithoutResult(status -> cleanup.purgeForAsset(alice.id, sample.asset().id()));
			assertThat(count("analysis_events", alice.id)).isZero();
			code(() -> events.read(alice.id, queued.id(), snapshot.eventCursor()), "NOT_FOUND");
		}
		record("t21-revocation-" + change, Map.of("change", change, "stream", text));
	}

	@Test void lateSettlementAdvancesCursorWithoutResettingRunVersionOrCreatingNewWork() throws Exception {
		var queued = submit(sample(alice), Scenario.SUCCESS);
		var lease = claim(queued);
		agents.start(lease);
		var invocation = agents.prepare(lease, null, null);
		var beforeCancel = agents.get(alice.id, queued.id());
		agents.cancel(alice.id, queued.id(), new VersionInput(beforeCancel.version()));
		var cancelled = agents.get(alice.id, queued.id());
		var before = counts();
		usage.settle(invocation.reservation(), 1, null);
		usage.release(lease);
		var settled = agents.get(alice.id, queued.id());
		assertThat(settled.version()).isEqualTo(cancelled.version());
		assertThat(Long.parseLong(settled.eventCursor())).isGreaterThan(Long.parseLong(cancelled.eventCursor()));
		assertThat(beforeCancel.usage().reservedMicros()).isEqualTo(1_000_000);
		assertThat(cancelled.usage().unknownMicros()).isEqualTo(1_000_000);
		assertThat(cancelled.usage().remainingMicros()).isEqualTo(beforeCancel.usage().remainingMicros());
		assertThat(settled.usage().settledMicros()).isEqualTo(1_000_000);
		assertThat(settled.usage().unknownMicros()).isZero();
		assertThat(settled.state()).isEqualTo(State.CANCELLED);
		assertThat(settled.report()).isNull();
		assertThat(events.read(alice.id, queued.id(), cancelled.eventCursor()).events()).extracting(Event::phase).containsExactly(Phase.USAGE_CHANGED);
		assertThat(counts()).isEqualTo(before);
		record("t21-late-settlement", Map.of("cancelled", cancelled, "settled", settled,
			"fixture", "A real reservation is settled explicitly after cancellation; no external model invocation."));
	}

	@Test void tombstoneAfterHistoryReadRevokesTheCapturedBatchBeforeNetworkWrite() throws Exception {
		var selected = sample(alice);
		var queued = submit(selected, Scenario.SUCCESS);
		claim(queued);
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var once = new AtomicBoolean();
		var preflightReads = new AtomicInteger();
		var readThread = new AtomicReference<String>();
		var captured = new AtomicReference<Batch>();
		doAnswer(call -> {
			var batch = (Batch) call.callRealMethod();
			if (queued.id().equals(call.getArgument(1))) {
				var thread = Thread.currentThread().getName();
				if (!thread.startsWith("analysis-event-read-")) preflightReads.incrementAndGet();
				else if (once.compareAndSet(false, true)) {
					assertThat(batch.events()).isNotEmpty();
					readThread.set(thread);
					captured.set(batch);
					entered.countDown();
					assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
				}
			}
			return batch;
		}).when(events).read(any(), any(), any());
		try (var readers = Executors.newSingleThreadExecutor()) {
			var response = readers.submit(() -> open(alice, queued.id(), "0", alice.id.toString()));
			try {
				assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
				assertThat(preflightReads).hasValue(1);
				assets.delete(alice.id, selected.asset().id(), UUID.randomUUID(), new AssetModels.VersionInput(selected.asset().version()));
			} finally { release.countDown(); }
			var text = drain(response.get(10, TimeUnit.SECONDS));
			record("t21-reader-batch-revocation", Map.of("stream", text, "read_thread", readThread.get(),
				"preflight_reads", preflightReads.get(), "captured_sequences", captured.get().events().stream().map(Event::sequence).toList(),
				"injection", "Only the analysis-event-read reader is gated after a nonempty history batch; controller preflight is not gated. A real tombstone commits before releasing the reader."));
			assertThat(text).contains("event: revoked", "NOT_FOUND").doesNotContain("event: phase");
		}
	}

	private double activeStreams() { return metrics.get("offerflow.analysis.stream.active").gauge().value(); }
	private Map<String, Long> counts() {
		return Map.of("runs", count("agent_runs", alice.id), "jobs", count("processing_jobs", alice.id),
			"inputs", count("agent_inputs", alice.id), "calls", count("usage_reservations", alice.id));
	}
	private List<Event> history(UUID run, String after) {
		var result = new ArrayList<Event>();
		for (var page = 0; page < 8; page++) {
			var batch = events.read(alice.id, run, after);
			result.addAll(batch.events());
			if (!batch.more()) return result;
			after = batch.events().getLast().sequence();
		}
		throw new AssertionError("History exceeded bounded retention");
	}
	private HttpResponse<InputStream> open(Client client, UUID run, String cursor, String expected) throws Exception {
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/analyses/" + run + "/events/stream?after=" + cursor))
			.timeout(Duration.ofSeconds(20)).header("Accept", "text/event-stream, application/json");
		if (expected != null) request.header("X-Expected-User", expected);
		var response = client.http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
		streams.add(response);
		return response;
	}
	private String drain(HttpResponse<InputStream> stream) throws Exception {
		var reader = Executors.newSingleThreadExecutor();
		try { return reader.submit(() -> new String(stream.body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).get(15, TimeUnit.SECONDS); }
		finally { stream.body().close(); reader.shutdownNow(); }
	}
	private static void await(java.util.function.BooleanSupplier ready, int seconds) throws InterruptedException {
		var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
		while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
		assertThat(ready.getAsBoolean()).isTrue();
	}
}
