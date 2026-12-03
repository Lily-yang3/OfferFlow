package dev.offerflow.agents;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import dev.offerflow.agents.AgentModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** Real protected HTTP and default pool; the spy only gates entry, then executes the production read. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false"})
@ActiveProfiles("integration")
class AgentPoolIT extends AgentIntegrationSupport {
	@Autowired HikariDataSource connections;
	@MockitoSpyBean AgentSources evidenceReads;

	@ParameterizedTest
	@ValueSource(strings = {"get", "list", "history"})
	void eightOuterHttpTransactionsReadSelectedEvidenceWithoutAnotherConnection(String route) throws Exception {
		defaultPool();
		var queued = submit(sample(alice), Scenario.SUCCESS);
		var ids = ConcurrentHashMap.<Long>newKeySet();
		var atBarrier = new AtomicReference<Pool>();
		var barrier = new CyclicBarrier(8, () -> atBarrier.set(pool()));
		doAnswer(call -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
			assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
			ids.add(db.queryForObject("SELECT CONNECTION_ID()", Long.class));
			barrier.await(10, TimeUnit.SECONDS);
			return call.callRealMethod();
		}).when(evidenceReads).status(any(), any());
		var path = switch (route) {
			case "get" -> "/api/analyses/" + queued.id();
			case "list" -> "/api/applications/" + alice.application + "/interviews/" + alice.interview + "/analyses";
			case "history" -> "/api/analyses/" + queued.id() + "/history";
			default -> throw new IllegalArgumentException(route);
		};
		var peakWaiting = new AtomicInteger();
		List<Reply> replies;
		try (var executor = Executors.newFixedThreadPool(8)) {
			var pending = new ArrayList<Future<Reply>>();
			for (var index = 0; index < 8; index++) pending.add(executor.submit(() -> reply(() -> alice.get(path))));
			replies = collect(pending, peakWaiting);
		}
		var after = pool();
		var reusable = reusableConnections();
		record("pool-read-" + route, Map.of("pool_maximum", connections.getMaximumPoolSize(),
			"connection_timeout_ms", connections.getConnectionTimeout(), "outer_connection_ids", ids,
			"at_barrier", atBarrier.get(), "peak_waiting", peakWaiting.get(), "after", after,
			"reusable_connection_ids", reusable, "replies", replies));
		assertThat(ids).hasSize(8);
		assertThat(atBarrier.get().active()).isEqualTo(8);
		assertThat(after.active()).isZero();
		assertThat(after.waiting()).isZero();
		assertThat(replies).extracting(Reply::status).containsOnly(200);
		assertThat(replies).allSatisfy(response -> {
			var body = json.readTree(response.body());
			var view = route.equals("get") ? body : route.equals("list") ? body.get("items").get(0) : body.get(0);
			assertThat(view.get("outdated").asBoolean()).isFalse();
			assertThat(view.get("input").get("id").asString()).isEqualTo(queued.input().id().toString());
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {"same-key", "same-asset"})
	void sevenDatabaseLockWaitersDoNotStarveTheCreatingHolder(String contention) throws Exception {
		defaultPool();
		var sample = sample(alice);
		var body = json.writeValueAsBytes(request(alice, sample, Scenario.SUCCESS));
		var key = UUID.randomUUID();
		var csrf = alice.csrf();
		var holderEntered = new CountDownLatch(1);
		var once = new AtomicBoolean();
		var observed = new AtomicReference<List<Long>>(List.of());
		var atRead = new AtomicReference<Pool>();
		var holderConnection = new AtomicLong();
		doAnswer(call -> {
			if (once.compareAndSet(false, true)) {
				assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
				assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isFalse();
				holderConnection.set(db.queryForObject("SELECT CONNECTION_ID()", Long.class));
				holderEntered.countDown();
				var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
				List<Long> waiters = List.of();
				while (waiters.size() != 7 && System.nanoTime() < deadline) {
					waiters = db.queryForList("""
						SELECT ID FROM information_schema.processlist
						WHERE DB=DATABASE() AND COMMAND='Query' AND ID<>CONNECTION_ID()
							AND INFO LIKE ? AND INFO LIKE ?
						""", Long.class,
						contention.equals("same-key") ? "%INSERT%idempotency_records%" : "%FROM assets%FOR UPDATE%",
						"%" + (contention.equals("same-key") ? key : sample.asset().id()) + "%");
					if (waiters.size() != 7) Thread.sleep(20);
				}
				observed.set(waiters);
				atRead.set(pool());
				assertThat(waiters).as("Seven actual SQL waiters on this holder's immutable key or asset").hasSize(7);
			}
			return call.callRealMethod();
		}).when(evidenceReads).status(any(), any());
		var peakWaiting = new AtomicInteger();
		List<Reply> replies;
		try (var executor = Executors.newFixedThreadPool(8)) {
			var pending = new ArrayList<Future<Reply>>();
			pending.add(executor.submit(() -> create(body, csrf, key)));
			assertThat(holderEntered.await(10, TimeUnit.SECONDS)).isTrue();
			for (var index = 0; index < 7; index++) {
				var nextKey = contention.equals("same-key") ? key : UUID.randomUUID();
				pending.add(executor.submit(() -> create(body, csrf, nextKey)));
			}
			replies = collect(pending, peakWaiting);
		}
		var after = pool();
		var reusable = reusableConnections();
		record("pool-create-" + contention, Map.of("pool_maximum", connections.getMaximumPoolSize(),
			"connection_timeout_ms", connections.getConnectionTimeout(), "holder_connection_id", holderConnection.get(),
			"database_waiter_ids", observed.get(), "before_nested_read", atRead.get(),
			"peak_waiting", peakWaiting.get(), "after", after, "reusable_connection_ids", reusable, "replies", replies));
		assertThat(observed.get()).hasSize(7).doesNotContain(holderConnection.get());
		assertThat(atRead.get().active()).isEqualTo(8);
		assertThat(after.active()).isZero();
		assertThat(after.waiting()).isZero();
		assertThat(replies).extracting(Reply::status).containsOnly(202);
		var runIds = replies.stream().map(response -> json.readTree(response.body()).get("id").asString()).distinct().toList();
		assertThat(runIds).hasSize(contention.equals("same-key") ? 1 : 8);
		assertThat(count("agent_runs", alice.id)).isEqualTo(runIds.size());
		assertThat(count("agent_inputs", alice.id)).isEqualTo(runIds.size());
		assertThat(count("agent_executions", alice.id)).isEqualTo(runIds.size());
		noFormalWrites();
	}

	private void defaultPool() {
		assertThat(connections.getMaximumPoolSize()).isEqualTo(8);
		assertThat(connections.getConnectionTimeout()).isEqualTo(5000);
	}
	private Pool pool() {
		var pool = connections.getHikariPoolMXBean();
		return new Pool(pool.getActiveConnections(), pool.getIdleConnections(), pool.getThreadsAwaitingConnection());
	}
	private record Pool(int active, int idle, int waiting) {}
	private record Reply(int status, String body, long elapsedMillis) {}
	private Reply create(byte[] body, String csrf, UUID key) throws Exception {
		return reply(() -> alice.send("POST", "/api/analyses", body, Map.of("Content-Type", "application/json",
			"X-CSRF-TOKEN", csrf, "X-Expected-User", alice.id.toString(), "Idempotency-Key", key.toString())));
	}
	private Reply reply(Callable<HttpResponse<byte[]>> request) throws Exception {
		var start = System.nanoTime();
		var response = request.call();
		return new Reply(response.statusCode(), new String(response.body(), java.nio.charset.StandardCharsets.UTF_8),
			TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
	}
	private List<Reply> collect(List<Future<Reply>> pending, AtomicInteger peakWaiting) throws Exception {
		var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (pending.stream().anyMatch(future -> !future.isDone()) && System.nanoTime() < deadline) {
			peakWaiting.accumulateAndGet(pool().waiting(), Math::max);
			Thread.sleep(10);
		}
		var replies = new ArrayList<Reply>();
		for (var future : pending) replies.add(future.get(5, TimeUnit.SECONDS));
		return replies;
	}
	private Set<Long> reusableConnections() throws Exception {
		var borrowed = new ArrayList<Connection>();
		var ids = new HashSet<Long>();
		try {
			for (var index = 0; index < 8; index++) borrowed.add(connections.getConnection());
			for (var connection : borrowed) {
				assertThat(connection.getAutoCommit()).isTrue();
				assertThat(connection.isReadOnly()).isFalse();
				try (var statement = connection.createStatement(); var row = statement.executeQuery("SELECT CONNECTION_ID(),@@autocommit")) {
					assertThat(row.next()).isTrue();
					ids.add(row.getLong(1));
					assertThat(row.getInt(2)).isEqualTo(1);
				}
			}
		} finally {
			for (var connection : borrowed) connection.close();
		}
		assertThat(ids).hasSize(8);
		return ids;
	}
}
