package dev.offerflow.agents;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import dev.offerflow.jobs.*;
import dev.offerflow.plans.*;
import dev.offerflow.plans.PlanModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false"})
@ActiveProfiles("integration")
class PlanPoolIT extends PlanIntegrationSupport {
	@MockitoSpyBean PlanService validation;
	@MockitoSpyBean JobMapper clock;

	@Test void sevenCompetingSubmissionsCannotStarveTheExecutorWithTheDefaultEightConnections() throws Exception {
		var seed = seed(true);
		var plan = withReminders(seed.plan());
		var confirmation = approve(plan);
		var body = json.writeValueAsBytes(new Submit(confirmation.id(), confirmation.binding()));
		var csrf = alice.csrf();
		var holderEntered = new CountDownLatch(1);
		var once = new AtomicBoolean();
		var holder = new AtomicLong();
		var waiters = new AtomicReference<List<Long>>();
		var atRead = new AtomicReference<Pool>();
		doAnswer(call -> {
			if (once.compareAndSet(false, true)) {
				assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
				assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isFalse();
				holder.set(db.queryForObject("SELECT CONNECTION_ID()", Long.class));
				holderEntered.countDown();
				try { waiters.set(waitForSql("FROM assets", seed.sample().asset().id(), 7)); }
				catch (AssertionError failure) {
					record("plan-pool-admission-observations", Map.of("pool", poolState(), "statements",
						db.queryForList("SELECT ID,STATE,INFO FROM information_schema.processlist WHERE DB=DATABASE() AND COMMAND='Query' AND ID<>CONNECTION_ID()")));
					throw failure;
				}
				atRead.set(poolState());
			}
			return call.callRealMethod();
		}).when(AopTestUtils.<PlanService>getUltimateTargetObject(validation)).validateCurrent(any(), any());
		var replies = new ArrayList<HttpResponse<byte[]>>();
		try (var pool = Executors.newFixedThreadPool(8)) {
			var pending = new ArrayList<Future<HttpResponse<byte[]>>>();
			Callable<HttpResponse<byte[]>> command = () -> alice.send("POST", "/api/plans/" + plan.id() + "/submissions", body,
				Map.of("Content-Type", "application/json", "X-CSRF-TOKEN", csrf, "X-Expected-User", alice.id.toString(),
					"Idempotency-Key", UUID.randomUUID().toString()));
			pending.add(pool.submit(command));
			await(holderEntered);
			for (var index = 0; index < 7; index++) pending.add(pool.submit(command));
			for (var future : pending) replies.add(future.get(15, TimeUnit.SECONDS));
		}
		assertThat(waiters.get()).hasSize(7).doesNotContain(holder.get());
		assertThat(atRead.get().active()).isEqualTo(8);
		assertThat(replies).extracting(HttpResponse::statusCode).containsExactly(200, 409, 409, 409, 409, 409, 409, 409);
		for (var reply : replies.subList(1, replies.size())) assertThat(error(reply, 409)).isEqualTo("CONFIRMATION_CONSUMED");
		oneFormalGroup(decode(replies.getFirst(), 200, SubmissionView.class));
		assertThat(count("plan_submissions", alice.id)).isEqualTo(8);
		var after = poolState();
		assertThat(after.active()).isZero();
		assertThat(after.waiting()).isZero();
		var reusable = reusableConnections();
		record("plan-default-pool-contention", Map.of("pool_maximum", connections.getMaximumPoolSize(),
			"connection_timeout_ms", connections.getConnectionTimeout(), "holder_connection_id", holder.get(),
			"actual_source_row_waiter_ids", waiters.get(), "before_nested_business_calls", atRead.get(),
			"after", after, "reusable_connections", reusable, "responses", replies.stream().map(reply -> json.readTree(reply.body())).toList()));
	}

	@ParameterizedTest @ValueSource(strings = {"confirm", "reject", "expire"})
	void humanReviewWaitingUsesNoExecutionResourcesAndNeitherResetsNorSpendsAgentAllowance(String decision) throws Exception {
		var seed = seed(true);
		var plan = withReminders(seed.plan());
		var before = analysisState(seed.analysis().id());
		assertThat(seed.analysis().activity().activeMillis()).isPositive();
		assertThat(seed.analysis().usage().calls()).isPositive();
		var origin = jobMapper.now();
		var logical = new AtomicReference<Instant>(origin);
		doAnswer(call -> logical.get()).when(clock).now();
		var confirmation = decision.equals("expire") ? approve(plan) : null;
		var waitedSeconds = decision.equals("expire") ? 601 : 181;
		logical.set(origin.plusSeconds(waitedSeconds));
		assertThat(decode(alice.get("/api/plans/" + plan.id()), 200, PlanModels.View.class).state()).isEqualTo(State.DRAFT);
		assertThat(planMapper.row(alice.id, plan.id()).binding()).isEqualTo(plan.binding());
		assertThat(jobs.get(alice.id, seed.analysis().job().id()).state()).isEqualTo(JobModels.JobState.COMPLETED);
		assertThat(count("plan_submissions", alice.id)).isZero();
		assertThat(usageMapper.heldSlots(alice.id)).isZero();
		assertThat(poolState().active()).isZero();
		var whileWaiting = reusableConnections();
		assertThat(analysisState(seed.analysis().id())).isEqualTo(before);
		if (decision.equals("confirm")) {
			var approved = approve(plan);
			oneFormalGroup(decode(submitPlan(alice, plan.id(), new Submit(approved.id(), approved.binding()), UUID.randomUUID()),
				200, SubmissionView.class));
		} else if (decision.equals("reject")) {
			assertThat(decode(alice.write("/api/plans/" + plan.id() + "/reject", new Revision(plan.revision()), null),
				200, PlanModels.View.class).state()).isEqualTo(State.REJECTED);
			noFormalWrites();
		} else {
			assertThat(decode(alice.get("/api/plans/" + plan.id() + "/confirmations/" + confirmation.id()),
				200, ConfirmationView.class).state()).isEqualTo(ConfirmationState.EXPIRED);
			assertThat(error(submitPlan(alice, plan.id(), new Submit(confirmation.id(), confirmation.binding()), UUID.randomUUID()), 409))
				.isEqualTo("CONFIRMATION_EXPIRED");
			noFormalWrites();
		}
		assertThat(analysisState(seed.analysis().id())).isEqualTo(before);
		assertThat(poolState().active()).isZero();
		assertThat(usageMapper.heldSlots(alice.id)).isZero();
		record("plan-bud-008-" + decision, Map.of("decision", decision, "logical_wait_seconds", waitedSeconds,
			"clock_boundary", "Test-only JobMapper.now override anchored to real database time; bounded logical advance, not a measured wall-clock wait or SQL activity-counter rewrite.",
			"persisted_activity_before_after", seed.analysis().activity(), "persisted_usage_before_after", seed.analysis().usage(),
			"model_action_count", mapper.actions(alice.id, seed.analysis().id()).stream().filter(action -> action.kind() == AgentModels.Kind.MODEL).count(),
			"all_source_actions_and_owner_global_ledgers_unchanged", true, "all_eight_connections_reusable_while_waiting", whileWaiting,
			"source_job_state", jobs.get(alice.id, seed.analysis().job().id()).state(), "physical_slots", usageMapper.heldSlots(alice.id)));
	}

	private Map<String, Object> analysisState(UUID analysis) {
		return Map.of("run", mapper.row(alice.id, analysis), "actions", mapper.actions(alice.id, analysis),
			"execution", mapper.current(alice.id, analysis), "ledgers", ledger(), "usage", usage.agentSummary(alice.id, analysis));
	}
	private Pool poolState() {
		var pool = connections.getHikariPoolMXBean();
		return new Pool(pool.getActiveConnections(), pool.getIdleConnections(), pool.getThreadsAwaitingConnection());
	}
	private record Pool(int active, int idle, int waiting) {}
	private Set<Long> reusableConnections() throws Exception {
		var borrowed = new ArrayList<Connection>();
		var ids = new HashSet<Long>();
		try {
			for (var index = 0; index < 8; index++) borrowed.add(connections.getConnection());
			for (var connection : borrowed) {
				assertThat(connection.getAutoCommit()).isTrue();
				assertThat(connection.isReadOnly()).isFalse();
				try (var statement = connection.createStatement(); var row = statement.executeQuery("SELECT CONNECTION_ID(),@@autocommit")) {
					assertThat(row.next()).isTrue(); ids.add(row.getLong(1));
					assertThat(row.getInt(2)).isEqualTo(1);
				}
			}
		} finally { for (var connection : borrowed) connection.close(); }
		assertThat(ids).hasSize(8);
		return ids;
	}
}
