package dev.offerflow.parsing;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.*;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.ParsingModels.*;
import static org.assertj.core.api.Assertions.*;

/** Real isolated MySQL/HTTP; original-verification checkpoints are explicit fixtures, not object-store evidence. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = {"offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false"})
@ActiveProfiles("integration")
class ParsingCoreIT {
	@Value("${local.server.port}") int port;
	@Autowired ParsingService parses;
	@Autowired ParsingMapper mapper;
	@Autowired UsageMapper usageMapper;
	@Autowired UsageBudgetService usage;
	@Autowired AssetService assets;
	@Autowired JobService jobs;
	@Autowired JobMapper jobMapper;
	@Autowired JdbcTemplate db;
	@Autowired JsonMapper json;
	@Autowired PlatformTransactionManager transactions;
	@Autowired PasswordEncoder passwords;
	@Autowired @Qualifier("material.parse") JobWorker.Handler handler;
	private Client alice, bob;

	@BeforeEach void fixture() throws Exception {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).matches("offerflow_upgrade_parsingcore_[a-f0-9]{12}");
		alice = new Client(); bob = new Client();
	}

	@AfterEach void cleanup() {
		for (var client : new Client[]{alice, bob}) {
			if (client == null) continue;
			db.update("DELETE FROM usage_reservations WHERE owner_id=?", client.id.toString());
			for (var id : db.queryForList("SELECT id FROM material_parses WHERE owner_id=? ORDER BY created_at DESC,id DESC", String.class, client.id.toString())) {
				db.update("DELETE FROM material_parses WHERE owner_id=? AND id=?", client.id.toString(), id);
			}
			for (var table : List.of("usage_budgets", "asset_runs", "assets", "outbox_recoveries", "outbox_events", "job_steps",
					"processing_jobs", "job_input_snapshots", "idempotency_records", "interviews", "applications")) {
				db.update("DELETE FROM " + table + " WHERE owner_id=?", client.id.toString());
			}
			db.update("DELETE FROM users WHERE id=?", client.id.toString());
			client.http.close();
		}
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_reservations", Integer.class)).isZero();
		db.update("DELETE FROM usage_budgets WHERE owner_id IS NULL AND budget_key LIKE 'demo:global:%'");
	}

	@Test void explicitDemoConsentOwnerCasAndIdempotencyAreEnforcedByRealHttp() throws Exception {
		var asset = ready(alice, 2);
		var path = "/api/assets/" + asset.id() + "/parses";
		var key = UUID.randomUUID();
		assertStatus(bob.write(path, create(asset), key), 404);
		assertStatus(alice.write(path, new Create(asset.version(), Scenario.SUCCESS, false), UUID.randomUUID()), 400);
		assertStatus(alice.write(path, new Create(asset.version() - 1, Scenario.SUCCESS, true), UUID.randomUUID()), 409);
		assertStatus(alice.send("POST", path, json.writeValueAsBytes(create(asset)), Map.of(
			"Content-Type", "application/json", "X-CSRF-TOKEN", "invalid", "Idempotency-Key", key.toString())), 403);
		assertStatus(bob.send("POST", path, json.writeValueAsBytes(create(asset)), Map.of(
			"Content-Type", "application/json", "X-CSRF-TOKEN", bob.csrf(), "Idempotency-Key", key.toString(), "X-Expected-User", alice.id.toString())), 401);
		var first = parsed(alice.write(path, create(asset), key), 201);
		assertThat(parsed(alice.write(path, create(asset), key), 201).id()).isEqualTo(first.id());
		assertStatus(alice.write(path, new Create(asset.version(), Scenario.INVALID_RESPONSE, true), key), 409);
		assertThat(first.simulated()).isTrue();
		assertThat(first.result()).isNull();
		assertThat(first.job().state()).isEqualTo(JobModels.JobState.QUEUED);
		assertStatus(bob.get("/api/parses/" + first.id()), 404);
		assertStatus(bob.get(path), 404);
		assertStatus(bob.write("/api/parses/" + first.id() + "/retry", new JobModels.VersionInput(0L), UUID.randomUUID()), 404);
		assertThat(count("material_parses", alice.id)).isEqualTo(1);
		assertThat(count("usage_reservations", alice.id)).isZero();
		assertThat(json.readTree(alice.get("/api/parsing/capabilities").body()).get("real_provider_enabled").asBoolean()).isFalse();
	}

	@Test void unverifiedOrDeletedOriginalsCannotStartAParseAndRollbackTheirSubmissionKeys() {
		var fresh = assets.initialize(alice.id, UUID.randomUUID(), new AssetModels.Initialize(alice.application, alice.interview,
			"synthetic.pdf", "application/pdf", AssetModels.Kind.PDF, 100));
		long keys = count("idempotency_records", alice.id);
		assertCode(() -> parses.create(alice.id, fresh.id(), UUID.randomUUID(), create(fresh)), "SOURCE_NOT_READY");
		var deleted = assets.delete(alice.id, fresh.id(), UUID.randomUUID(), new AssetModels.VersionInput(fresh.version()));
		assertCode(() -> parses.create(alice.id, fresh.id(), UUID.randomUUID(), create(deleted)), "NOT_FOUND");
		assertThat(count("material_parses", alice.id)).isZero();
		assertThat(count("idempotency_records", alice.id)).isEqualTo(keys + 2);
	}

	@Test void concurrentSameKeyReplaysAndDifferentKeysCannotQueueTwoActiveParses() throws Exception {
		var asset = ready(alice, 1);
		var key = UUID.randomUUID();
		var same = concurrent(() -> parses.create(alice.id, asset.id(), key, create(asset)),
			() -> parses.create(alice.id, asset.id(), key, create(asset)));
		assertThat(same.getFirst().id()).isEqualTo(same.getLast().id());
		assertThat(count("material_parses", alice.id)).isEqualTo(1);
		jobs.cancel(alice.id, same.getFirst().job().id(), same.getFirst().job().version());
		var competing = concurrent(() -> createOutcome(asset), () -> createOutcome(asset));
		assertThat(competing).containsExactlyInAnyOrder("created", "PARSING_IN_PROGRESS");
		assertThat(mapper.active(alice.id, asset.id())).isEqualTo(1);
		assertThat(parses.get(alice.id, same.getFirst().id()).canRetry()).isFalse();
	}

	@Test void successfulCheckpointUsesDurableSourceAndSettlementAndDuplicateDeliveryDoesNotBillTwice() {
		var asset = ready(alice, 2);
		var queued = submit(asset, Scenario.SUCCESS);
		var event = event(queued);
		var worker = worker(handler);
		assertThat(worker.process(event).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var complete = parses.get(alice.id, queued.id());
		assertThat(complete.result().segments()).hasSize(2);
		assertThat(complete.result().sourceSha256()).isEqualTo(asset.media().sha256());
		assertThat(complete.result().simulated()).isTrue();
		assertThat(complete.usage().calls()).isEqualTo(1);
		assertThat(complete.usage().settledMicros()).isEqualTo(2_000_000);
		assertThat(complete.usage().unknownMicros()).isZero();
		assertThat(worker.process(event).claim()).isEqualTo(JobModels.ClaimStatus.DUPLICATE);
		assertThat(parses.get(alice.id, queued.id())).isEqualTo(complete);
		assertThat(usageMapper.row(alice.id, complete.result().reservationId()).state()).isEqualTo(UsageModels.State.SETTLED);
	}

	@Test void retryLineageKeepsOriginalForeignKeysWithoutAnUndeletableRootSelfReference() {
		var first = submit(ready(alice, 1), Scenario.SUCCESS);
		var cancelled = jobs.cancel(alice.id, first.job().id(), first.job().version());
		var next = parses.retry(alice.id, first.id(), UUID.randomUUID(), new JobModels.VersionInput(cancelled.version()));
		assertThat(next.rootId()).isEqualTo(first.id());
		var other = submit(ready(alice, 1), Scenario.SUCCESS);
		assertThatThrownBy(() -> db.update("UPDATE material_parses SET root_id=? WHERE id=?", other.id().toString(), next.id().toString()))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> db.update("DELETE FROM material_parses WHERE id=?", first.id().toString()))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThat(db.update("DELETE FROM material_parses WHERE id=?", next.id().toString())).isEqualTo(1);
		assertThat(db.update("DELETE FROM material_parses WHERE id=?", first.id().toString())).isEqualTo(1);
		assertThat(parses.get(alice.id, other.id()).id()).isEqualTo(other.id());
	}

	@Test void rateLimitRetriesOnlyThroughTheDurableJobAndKeepsBothInvocationRecords() {
		var queued = submit(ready(alice, 1), Scenario.RATE_LIMIT_ONCE);
		assertThat(worker(handler).process(event(queued)).failure()).isEqualTo(JobModels.Failure.TRANSIENT_FAILURE);
		var waiting = parses.get(alice.id, queued.id());
		assertThat(waiting.job().state()).isEqualTo(JobModels.JobState.RETRY_WAIT);
		assertThat(waiting.problem()).isEqualTo(Problem.RATE_LIMITED);
		assertThat(waiting.usage().calls()).isEqualTo(1);
		assertThat(waiting.usage().settledMicros()).isZero();
		due(queued.job().id());
		worker(handler).process(event(parses.get(alice.id, queued.id())));
		var complete = parses.get(alice.id, queued.id());
		assertThat(complete.job().state()).isEqualTo(JobModels.JobState.COMPLETED);
		assertThat(complete.job().steps().getFirst().attempt()).isEqualTo(2);
		assertThat(complete.problem()).isNull();
		assertThat(complete.usage().calls()).isEqualTo(2);
		assertThat(complete.usage().settledMicros()).isEqualTo(1_000_000);
	}

	@Test void timeoutUnknownUsageAndTheSixCallCapSurviveExplicitRetryAndIdempotentReplay() {
		var original = submit(ready(alice, 1), Scenario.TIMEOUT_UNKNOWN);
		finishAutomatic(original);
		var failed = parses.get(alice.id, original.id());
		assertThat(failed.job().state()).isEqualTo(JobModels.JobState.FAILED);
		assertThat(failed.usage().unknownMicros()).isEqualTo(3_000_000);
		assertThat(failed.usage().settledMicros()).isZero();
		assertThat(failed.canRetry()).isTrue();
		var key = UUID.randomUUID();
		var input = new JobModels.VersionInput(failed.job().version());
		var retry = parses.retry(alice.id, failed.id(), key, input);
		assertThat(parses.retry(alice.id, failed.id(), key, input).id()).isEqualTo(retry.id());
		assertThat(retry.rootId()).isEqualTo(original.id());
		assertThat(retry.previousId()).isEqualTo(original.id());
		assertThat(retry.usage().calls()).isEqualTo(3);
		assertThat(parses.get(alice.id, original.id()).canRetry()).isFalse();
		finishAutomatic(retry);
		var exhausted = parses.get(alice.id, retry.id());
		assertThat(exhausted.usage().calls()).isEqualTo(6);
		assertThat(exhausted.usage().unknownMicros()).isEqualTo(6_000_000);
		assertThat(exhausted.usage().remainingMicros()).isEqualTo(594_000_000);
		assertThat(exhausted.canRetry()).isFalse();
		assertCode(() -> parses.retry(alice.id, retry.id(), UUID.randomUUID(), new JobModels.VersionInput(exhausted.job().version())),
			"PARSING_NOT_RETRYABLE");
	}

	@Test void invalidBodyKeepsKnownUsageAndIsNotRetriedIntoASampleSuccess() {
		var queued = submit(ready(alice, 1), Scenario.INVALID_RESPONSE);
		var receipt = worker(handler).process(event(queued));
		assertThat(receipt.failure()).isEqualTo(JobModels.Failure.INVALID_RESULT);
		var failed = parses.get(alice.id, queued.id());
		assertThat(failed.job().state()).isEqualTo(JobModels.JobState.FAILED);
		assertThat(failed.result()).isNull();
		assertThat(failed.canRetry()).isFalse();
		assertThat(failed.problem()).isEqualTo(Problem.INVALID_RESPONSE);
		assertThat(failed.usage().calls()).isEqualTo(1);
		assertThat(failed.usage().settledMicros()).isEqualTo(1_000_000);
	}

	@Test void submissionAndUsageAdmissionRollbackTheirEntireTransactions() {
		var asset = ready(alice, 1);
		var tx = new TransactionTemplate(transactions);
		long jobsBefore = count("processing_jobs", alice.id), keysBefore = count("idempotency_records", alice.id);
		tx.executeWithoutResult(status -> {
			submit(asset, Scenario.SUCCESS);
			assertThat(count("material_parses", alice.id)).isEqualTo(1);
			status.setRollbackOnly();
		});
		assertThat(count("material_parses", alice.id)).isZero();
		assertThat(count("processing_jobs", alice.id)).isEqualTo(jobsBefore);
		assertThat(count("idempotency_records", alice.id)).isEqualTo(keysBefore);
		var queued = submit(asset, Scenario.SUCCESS);
		var lease = claim(queued);
		tx.executeWithoutResult(status -> {
			parses.prepare(lease);
			assertThat(count("usage_reservations", alice.id)).isEqualTo(1);
			status.setRollbackOnly();
		});
		assertThat(count("usage_reservations", alice.id)).isZero();
		assertThat(count("usage_budgets", alice.id)).isZero();
		assertThat(jobs.renew(lease)).isTrue();
	}

	@Test void uncertainInterruptedInvocationRetainsItsReservationAndAllowsOnlyMatchingLateSettlement() {
		var queued = submit(ready(alice, 2), Scenario.SUCCESS);
		var lease = claim(queued);
		var prepared = parses.prepare(lease);
		assertThat(usage.summary(alice.id, queued.id()).reservedMicros()).isEqualTo(2_000_000);
		expire(queued.job().id());
		assertThat(usage.summary(alice.id, queued.id()).unknownMicros()).isEqualTo(2_000_000);
		assertThat(usage.summary(alice.id, queued.id()).reservedMicros()).isZero();
		assertThat(jobs.recover(queued.job().id())).isTrue();
		usage.settle(prepared.reservation(), 1, null);
		usage.settle(prepared.reservation(), 1, null);
		var summary = usage.summary(alice.id, queued.id());
		assertThat(summary.calls()).isEqualTo(1);
		assertThat(summary.settledMicros()).isEqualTo(1_000_000);
		assertThat(summary.unknownMicros()).isZero();
		assertThat(summary.remainingMicros()).isEqualTo(599_000_000);
		assertThatThrownBy(() -> usage.settle(prepared.reservation(), 2, null)).isInstanceOf(IllegalStateException.class);
		assertThat(parses.get(alice.id, queued.id()).result()).isNull();
	}

	@Test void deletionWhileProviderIsOutsideTransactionsBlocksTheOldWorkerAndEveryNewResultRead() throws Exception {
		var asset = ready(alice, 1);
		var queued = submit(asset, Scenario.SUCCESS);
		var barrier = new BlockingProvider();
		try (var pool = Executors.newSingleThreadExecutor()) {
			var pending = pool.submit(() -> worker(blockingHandler(barrier)).process(event(queued)));
			try {
				assertThat(barrier.entered.await(10, TimeUnit.SECONDS)).isTrue();
				assertThat(parses.get(alice.id, queued.id()).usage().reservedMicros()).isEqualTo(1_000_000);
				assets.delete(alice.id, asset.id(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version()));
				assertCode(() -> parses.get(alice.id, queued.id()), "NOT_FOUND");
				assertCode(() -> parses.list(alice.id, asset.id(), null, 5), "NOT_FOUND");
				assertStatus(alice.get("/api/parses/" + queued.id()), 404);
				assertThat(jobs.get(alice.id, queued.job().id()).inputAvailable()).isFalse();
			} finally { barrier.release.countDown(); }
			assertThat(pending.get(15, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.STALE);
		}
		assertThat(jobMapper.steps(alice.id, queued.job().id()).getFirst().resultJson()).isNull();
		assertThat(usage.summary(alice.id, queued.id()).settledMicros()).isEqualTo(1_000_000);
	}

	@Test void cancellationDoesNotEraseUsageOrLetAnInFlightSuccessReopenTheJob() throws Exception {
		var queued = submit(ready(alice, 1), Scenario.SUCCESS);
		var barrier = new BlockingProvider();
		try (var pool = Executors.newSingleThreadExecutor()) {
			var pending = pool.submit(() -> worker(blockingHandler(barrier)).process(event(queued)));
			try {
				assertThat(barrier.entered.await(10, TimeUnit.SECONDS)).isTrue();
				var current = jobs.get(alice.id, queued.job().id());
				assertStatus(alice.write("/api/jobs/" + current.id() + "/cancel", new JobModels.VersionInput(current.version()), null), 200);
				assertThat(parses.get(alice.id, queued.id()).result()).isNull();
				assertThat(parses.get(alice.id, queued.id()).usage().unknownMicros()).isEqualTo(1_000_000);
			} finally { barrier.release.countDown(); }
			assertThat(pending.get(15, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.STALE);
		}
		var cancelled = parses.get(alice.id, queued.id());
		assertThat(cancelled.job().state()).isEqualTo(JobModels.JobState.CANCELLED);
		assertThat(cancelled.result()).isNull();
		assertThat(cancelled.usage().settledMicros()).isEqualTo(1_000_000);
	}

	@Test void expiredLeaseCannotPublishAfterItsReplacementButBothRealInvocationsRemainAccounted() throws Exception {
		var queued = submit(ready(alice, 1), Scenario.SUCCESS);
		var barrier = new BlockingProvider();
		UUID checkpoint;
		try (var pool = Executors.newSingleThreadExecutor()) {
			var old = pool.submit(() -> worker(blockingHandler(barrier)).process(event(queued)));
			try {
				assertThat(barrier.entered.await(10, TimeUnit.SECONDS)).isTrue();
				expire(queued.job().id());
				assertThat(jobs.recover(queued.job().id())).isTrue();
				due(queued.job().id());
				assertThat(worker(handler).process(event(parses.get(alice.id, queued.id()))).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
				checkpoint = jobMapper.steps(alice.id, queued.job().id()).getFirst().resultId();
				assertThat(parses.get(alice.id, queued.id()).usage().unknownMicros()).isEqualTo(1_000_000);
			} finally { barrier.release.countDown(); }
			assertThat(old.get(15, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.STALE);
		}
		var completed = parses.get(alice.id, queued.id());
		assertThat(completed.job().steps().getFirst().resultId()).isEqualTo(checkpoint);
		assertThat(completed.usage().calls()).isEqualTo(2);
		assertThat(completed.usage().settledMicros()).isEqualTo(2_000_000);
		assertThat(completed.result().reservationId()).isNotNull();
	}

	@Test void globalBudgetAtomicallyAdmitsOnlyOneOfTwoCompetingOwners() throws Exception {
		var firstAsset = ready(alice, 100);
		var secondAsset = ready(bob, 100);
		var first = submit(firstAsset, Scenario.SUCCESS);
		var second = parses.create(bob.id, secondAsset.id(), UUID.randomUUID(), create(secondAsset));
		var key = "demo:global:" + jobMapper.now().atOffset(ZoneOffset.UTC).toLocalDate();
		usageMapper.ensure(key, null, UsageBudgetRules.GLOBAL_LIMIT, 2000);
		db.update("UPDATE usage_budgets SET settled_micros=? WHERE budget_key=?", UsageBudgetRules.GLOBAL_LIMIT - 100_000_000, key);
		var outcomes = concurrent(() -> worker(handler).process(event(first)), () -> worker(handler).process(event(second)));
		assertThat(outcomes).filteredOn(item -> item.failure() == null).hasSize(1);
		assertThat(outcomes).filteredOn(item -> item.failure() == JobModels.Failure.PERMANENT_FAILURE).hasSize(1);
		assertThat(db.queryForObject("SELECT settled_micros FROM usage_budgets WHERE budget_key=?", Long.class, key)).isEqualTo(UsageBudgetRules.GLOBAL_LIMIT);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_reservations", Integer.class)).isEqualTo(1);
		assertThat(List.of(parses.get(alice.id, first.id()), parses.get(bob.id, second.id())))
			.filteredOn(item -> item.problem() == Problem.BUDGET_EXCEEDED).hasSize(1);
	}

	@Test void ownerDailyBudgetCannotBeBypassedByStartingAnotherAssetOrRequest() throws Exception {
		var first = submit(ready(alice, 100), Scenario.SUCCESS);
		var second = submit(ready(alice, 100), Scenario.SUCCESS);
		var day = jobMapper.now().atOffset(ZoneOffset.UTC).toLocalDate();
		var key = "demo:owner:" + alice.id + ":" + day;
		usageMapper.ensure(key, alice.id, UsageBudgetRules.OWNER_LIMIT, 200);
		db.update("UPDATE usage_budgets SET settled_micros=? WHERE budget_key=?", UsageBudgetRules.OWNER_LIMIT - 100_000_000, key);
		var outcomes = concurrent(() -> worker(handler).process(event(first)), () -> worker(handler).process(event(second)));
		assertThat(outcomes).filteredOn(item -> item.failure() == null).hasSize(1);
		assertThat(count("usage_reservations", alice.id)).isEqualTo(1);
		assertThat(db.queryForObject("SELECT held_micros+settled_micros FROM usage_budgets WHERE budget_key=?", Long.class, key))
			.isEqualTo(UsageBudgetRules.OWNER_LIMIT);
	}

	@Test void forgedLeaseBodyIsIgnoredAndInvalidOwnerOrUsageBindingsCannotPublishText() {
		var queued = submit(ready(alice, 1), Scenario.SUCCESS);
		var lease = claim(queued);
		var forged = new JobModels.Lease(lease.event(), lease.workerId(), lease.generation(), lease.stepName(),
			"{\"owner_id\":\"" + bob.id + "\",\"asset_id\":\"" + UUID.randomUUID() + "\"}", List.of());
		var result = json.readValue(handler.execute(forged), Result.class);
		assertThat(result.assetId()).isEqualTo(queued.assetId());
		assertThatThrownBy(() -> db.update("UPDATE usage_reservations SET owner_id=? WHERE id=?", bob.id.toString(), result.reservationId().toString()))
			.isInstanceOf(DataIntegrityViolationException.class);
		var wrong = new Result(result.parseId(), UUID.randomUUID(), result.sourceSha256(), result.processorVersion(),
			true, result.reservationId(), result.segments());
		assertThat(jobs.complete(lease, json.writeValueAsString(wrong))).isEqualTo(JobModels.FinishStatus.COMMITTED);
		assertThatThrownBy(() -> parses.get(alice.id, queued.id())).isInstanceOf(IllegalStateException.class);
	}

	@Test void budgetDatabaseConstraintsRejectNegativeOrUnknownAsZeroSettlement() {
		var queued = submit(ready(alice, 1), Scenario.SUCCESS);
		var prepared = parses.prepare(claim(queued));
		usage.unknown(prepared.reservation(), Problem.TIMEOUT_UNKNOWN);
		assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(() -> db.update(
			"UPDATE usage_reservations SET actual_units=0,settled_micros=0 WHERE id=?", prepared.reservation().id().toString()))
			.satisfies(failure -> {
				Assertions.assertNotNull(failure.getSQLException());
				assertThat(failure.getSQLException().getErrorCode()).isEqualTo(3819);
				assertThat(failure.getSQLException().getMessage()).contains("ck_usage_settlement");
			});
		assertThat(usage.summary(alice.id, queued.id()).unknownMicros()).isEqualTo(1_000_000);
	}

	@Test void creationAndDeletionSerializeAtTheAssetAndNoQueuedParseEscapesTheTombstone() throws Exception {
		var asset = ready(alice, 1);
		var outcomes = concurrent(() -> {
			try { return parses.create(alice.id, asset.id(), UUID.randomUUID(), create(asset)).id().toString(); }
			catch (AppException failure) { assertThat(failure.code()).isEqualTo("NOT_FOUND"); return "deleted-first"; }
		}, () -> {
			assets.delete(alice.id, asset.id(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version()));
			return "deleted";
		});
		assertThat(outcomes).contains("deleted");
		assertCode(() -> parses.list(alice.id, asset.id(), null, 5), "NOT_FOUND");
		for (var id : db.queryForList("SELECT job_id FROM material_parses WHERE asset_id=?", String.class, asset.id().toString())) {
			assertThat(jobs.get(alice.id, UUID.fromString(id)).inputAvailable()).isFalse();
			assertThat(jobs.get(alice.id, UUID.fromString(id)).state()).isEqualTo(JobModels.JobState.EXPIRED);
		}
	}

	@Test void deletedCompletedResultIsNotReadableAndPagedHistoryNeverCreatesNewJobs() throws Exception {
		var asset = ready(alice, 1);
		var first = submit(asset, Scenario.SUCCESS); worker(handler).process(event(first));
		var second = submit(asset, Scenario.SUCCESS); worker(handler).process(event(second));
		var page1 = parses.list(alice.id, asset.id(), null, 1);
		assertThat(page1.items()).hasSize(1);
		var page2 = parses.list(alice.id, asset.id(), page1.nextCursor(), 1);
		assertThat(page2.nextCursor()).isNull();
		assertThat(List.of(page1.items().getFirst().id(), page2.items().getFirst().id())).containsExactly(second.id(), first.id());
		long before = count("processing_jobs", alice.id);
		assertThat(parsed(alice.get("/api/parses/" + first.id()), 200).result()).isNotNull();
		assertThat(count("processing_jobs", alice.id)).isEqualTo(before);
		assets.delete(alice.id, asset.id(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version()));
		assertStatus(alice.get("/api/parses/" + first.id()), 404);
		assertStatus(alice.get("/api/assets/" + asset.id() + "/parses"), 404);
		assertThat(jobMapper.steps(alice.id, first.job().id()).getFirst().resultJson()).isNotNull();
	}

	private AssetModels.View ready(Client client, int pages) {
		var fresh = assets.initialize(client.id, UUID.randomUUID(), new AssetModels.Initialize(client.application, client.interview,
			"synthetic.pdf", "application/pdf", AssetModels.Kind.PDF, 100));
		var upload = assets.beginUpload(client.id, fresh.id(), fresh.version());
		var digest = new AssetModels.Digest("a".repeat(64), 100);
		assets.stageUpload(client.id, fresh.id(), upload.uploadToken(), digest);
		var stored = assets.recordStored(client.id, fresh.id(), upload.uploadToken(), digest);
		var queued = assets.complete(client.id, fresh.id(), UUID.randomUUID(), new AssetModels.VersionInput(stored.version()));
		var lease = jobs.claim(jobMapper.envelope(queued.verification().dispatches().getFirst().id()), UUID.randomUUID()).lease();
		jobs.complete(lease, json.writeValueAsString(new AssetModels.Verification(fresh.id(), digest.sha256(), true, null,
			new AssetModels.Media(AssetModels.Format.PDF, digest.sha256(), 100, null, null, null, pages))));
		return assets.get(client.id, fresh.id());
	}
	private View submit(AssetModels.View asset, Scenario scenario) {
		return parses.create(alice.id, asset.id(), UUID.randomUUID(), new Create(asset.version(), scenario, true));
	}
	private static Create create(AssetModels.View asset) { return new Create(asset.version(), Scenario.SUCCESS, true); }
	private JobModels.Envelope event(View view) {
		var job = jobMapper.workerJob(view.job().id());
		return jobMapper.envelope(jobs.get(job.ownerId(), job.id()).dispatches().getLast().id());
	}
	private JobModels.Lease claim(View view) {
		var claim = jobs.claim(event(view), UUID.randomUUID());
		assertThat(claim.status()).isEqualTo(JobModels.ClaimStatus.ACQUIRED); return claim.lease();
	}
	private JobWorker worker(JobWorker.Handler chosen) { return new JobWorker(jobs, Map.of(ParsingService.STEP, chosen), UUID.randomUUID(), json); }
	private JobWorker.Handler blockingHandler(ProviderAdapter provider) { return new ParsingHandler(parses, usage, provider, json); }
	private void finishAutomatic(View view) {
		for (int attempt = 1; attempt <= 3; attempt++) {
			due(view.job().id());
			worker(handler).process(event(view));
		}
	}
	private void expire(UUID job) {
		db.update("UPDATE job_steps SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RUNNING'", job.toString());
	}
	private void due(UUID job) {
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", job.toString());
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", job.toString());
	}
	private long count(String table, UUID owner) { return db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=?", Long.class, owner.toString()); }
	private String createOutcome(AssetModels.View asset) {
		try { submit(asset, Scenario.SUCCESS); return "created"; }
		catch (AppException failure) { return failure.code(); }
	}
	private View parsed(HttpResponse<byte[]> response, int status) {
		assertStatus(response, status); return json.readValue(response.body(), View.class);
	}
	private static void assertStatus(HttpResponse<byte[]> response, int status) { assertThat(response.statusCode()).isEqualTo(status); }
	private static void assertCode(Runnable action, String code) {
		assertThatExceptionOfType(AppException.class).isThrownBy(action::run).satisfies(failure -> assertThat(failure.code()).isEqualTo(code));
	}
	private static <T> List<T> concurrent(Callable<T> first, Callable<T> second) throws Exception {
		var start = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var a = pool.submit(() -> { start.await(); return first.call(); });
			var b = pool.submit(() -> { start.await(); return second.call(); });
			start.countDown();
			return List.of(a.get(25, TimeUnit.SECONDS), b.get(25, TimeUnit.SECONDS));
		}
	}
	private static final class BlockingProvider implements ProviderAdapter {
		final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
		private final DemoProvider delegate = new DemoProvider();
		@Override public UsageModels.Quote quote(AssetModels.Media media) { return delegate.quote(media); }
		@Override public ProviderResult parse(AssetModels.Media media, Scenario scenario, int attempt) {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			entered.countDown();
			try { if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("Test provider barrier timed out"); }
			catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
			return delegate.parse(media, scenario, attempt);
		}
	}
	private final class Client {
		final UUID id = UUID.randomUUID(), application = UUID.randomUUID(), interview = UUID.randomUUID();
		final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
			.connectTimeout(Duration.ofSeconds(5)).build();
		Client() throws Exception {
			var username = "parse-" + id;
			var password = UUID.randomUUID().toString();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic parsing','UTC',UTC_TIMESTAMP(6))",
				id.toString(), username, passwords.encode(password));
			db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Synthetic parsing','Synthetic role','INTERVIEWING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
				application.toString(), id.toString());
			db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Synthetic round','COMPLETED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
				interview.toString(), id.toString(), application.toString());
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
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20))
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
			headers.forEach(request::header);
			return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
		}
	}
}
