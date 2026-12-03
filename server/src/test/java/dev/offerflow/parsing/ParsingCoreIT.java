package dev.offerflow.parsing;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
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
import dev.offerflow.evidence.*;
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
	@Autowired AssetMapper originalMapper;
	@Autowired EvidenceService evidence;
	@Autowired EvidenceMapper evidenceMapper;
	@Autowired JobService jobs;
	@Autowired JobMapper jobMapper;
	@Autowired JdbcTemplate db;
	@Autowired JsonMapper json;
	@Autowired PlatformTransactionManager transactions;
	@Autowired PasswordEncoder passwords;
	@Autowired @Qualifier("material.parse") JobWorker.Handler handler;
	private Client alice, bob;

	@BeforeEach void fixture() throws Exception {
		dev.offerflow.evals.EvaluationScope.database(db, "offerflow_upgrade_parsingcore_[a-f0-9]{12}");
		alice = new Client(); bob = new Client();
	}

	@AfterEach void cleanup() {
		for (var client : new Client[]{alice, bob}) {
			if (client == null) continue;
			db.update("DELETE FROM evidence_bodies WHERE owner_id=?", client.id.toString());
			for (var id : db.queryForList("SELECT id FROM evidence_revisions WHERE owner_id=? ORDER BY version DESC", String.class, client.id.toString())) {
				db.update("DELETE FROM evidence_revisions WHERE owner_id=? AND id=?", client.id.toString(), id);
			}
			db.update("DELETE FROM evidence_fragments WHERE owner_id=?", client.id.toString());
			db.update("DELETE FROM evidence_documents WHERE owner_id=?", client.id.toString());
			db.update("DELETE FROM usage_reservations WHERE owner_id=?", client.id.toString());
			db.update("DELETE FROM usage_slot_recoveries WHERE owner_id=?", client.id.toString());
			db.update("DELETE FROM usage_execution_slots WHERE owner_id=?", client.id.toString());
			for (var id : db.queryForList("SELECT id FROM material_parses WHERE owner_id=? ORDER BY created_at DESC,id DESC", String.class, client.id.toString())) {
				db.update("DELETE FROM material_parses WHERE owner_id=? AND id=?", client.id.toString(), id);
			}
			for (var table : List.of("usage_budgets", "asset_runs", "assets", "outbox_recoveries", "outbox_events", "job_steps",
					"processing_jobs", "job_input_snapshots", "idempotency_records", "application_material_versions",
					"jd_snapshots", "resume_versions", "application_stage_history", "interviews", "applications")) {
				db.update("DELETE FROM " + table + " WHERE owner_id=?", client.id.toString());
			}
			db.update("DELETE FROM users WHERE id=?", client.id.toString());
			db.update("DELETE FROM usage_concurrency_scopes WHERE scope_key=?", "owner:" + client.id);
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
		var settledRows = db.queryForList("SELECT * FROM usage_reservations ORDER BY id");
		var settledBudgets = db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key");
		usage.settle(prepared.reservation(), 1, null);
		assertThat(db.queryForList("SELECT * FROM usage_reservations ORDER BY id")).isEqualTo(settledRows);
		assertThat(db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key")).isEqualTo(settledBudgets);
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
				var deleting = assets.delete(alice.id, asset.id(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version()));
				var cleanup = originalDeletion(deleting);
				var purge = assets.purgeDerived(cleanup);
				assertThat(jobs.complete(cleanup, json.writeValueAsString(purge))).isEqualTo(JobModels.FinishStatus.COMMITTED);
				assertThat(assets.get(alice.id, asset.id()).state()).isEqualTo(AssetModels.State.DELETED);
				assertThat(usage.summary(alice.id, queued.id()).unknownMicros()).isEqualTo(1_000_000);
				assertCode(() -> parses.get(alice.id, queued.id()), "NOT_FOUND");
				assertCode(() -> parses.list(alice.id, asset.id(), null, 5), "NOT_FOUND");
				assertStatus(alice.get("/api/parses/" + queued.id()), 404);
				assertThat(jobs.get(alice.id, queued.job().id()).inputAvailable()).isFalse();
			} finally { barrier.release.countDown(); }
			assertThat(pending.get(15, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.STALE);
		}
		assertThat(jobMapper.steps(alice.id, queued.job().id()).getFirst().resultJson()).isNull();
		assertThat(usage.summary(alice.id, queued.id()).settledMicros()).isEqualTo(1_000_000);
		assertThat(mapper.row(alice.id, queued.id()).mediaJson()).isEqualTo("{\"purged\":true}");
		assertThat(jobMapper.input(alice.id, queued.job().inputSnapshotId()).content()).isEqualTo("{\"purged\":true}");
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
				var beforeRepeat = parses.get(alice.id, queued.id()).usage();
				var cancelled = jobs.get(alice.id, current.id());
				assertStatus(alice.write("/api/jobs/" + current.id() + "/cancel", new JobModels.VersionInput(cancelled.version()), null), 200);
				assertThat(parses.get(alice.id, queued.id()).usage()).isEqualTo(beforeRepeat);
			} finally { barrier.release.countDown(); }
			assertThat(pending.get(15, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.STALE);
		}
		var cancelled = parses.get(alice.id, queued.id());
		assertThat(cancelled.job().state()).isEqualTo(JobModels.JobState.CANCELLED);
		assertThat(cancelled.result()).isNull();
		assertThat(cancelled.usage().settledMicros()).isEqualTo(1_000_000);
		assertThat(jobMapper.steps(alice.id, queued.job().id()).getFirst().resultJson()).isNull();
		for (var table : List.of("learning_tasks", "calendar_events", "interview_reminders", "notifications")) {
			assertThat(count(table, alice.id)).isZero();
		}
	}

	@Test void knownUninvokedReservationReleasesOnlyItsOwnHoldAndRepeatedReceiptIsIdempotent() {
		var queued = submit(ready(alice, 1), Scenario.SUCCESS);
		var prepared = parses.prepare(claim(queued));
		assertThat(usage.summary(alice.id, queued.id()).reservedMicros()).isEqualTo(1_000_000);
		var current = jobs.get(alice.id, queued.job().id());
		jobs.cancel(alice.id, current.id(), current.version());
		// This fixture holds the reservation before any provider invocation; its zero receipt is known, not guessed.
		usage.settle(prepared.reservation(), 0, null);
		var settled = usage.summary(alice.id, queued.id());
		assertThat(settled.reservedMicros()).isZero();
		assertThat(settled.unknownMicros()).isZero();
		assertThat(settled.settledMicros()).isZero();
		assertThat(settled.calls()).isEqualTo(1);
		assertThat(settled.remainingMicros()).isEqualTo(UsageBudgetRules.REQUEST_LIMIT);
		var receipt = usageMapper.row(alice.id, prepared.reservation().id());
		assertThat(receipt.state()).isEqualTo(UsageModels.State.SETTLED);
		assertThat(receipt.actualUnits()).isZero();
		assertThat(receipt.problem()).isNull();
		var ledger = db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key");
		usage.settle(prepared.reservation(), 0, null);
		assertThat(usage.summary(alice.id, queued.id())).isEqualTo(settled);
		assertThat(db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key")).isEqualTo(ledger);
		assertThat(parses.get(alice.id, queued.id()).result()).isNull();
	}

	@Test void unavailableBudgetStorageFailsClosedBeforeProviderWhileOrdinaryHttpStillWorks() throws Exception {
		var queued = submit(ready(alice, 1), Scenario.SUCCESS);
		var provider = new CountingProvider();
		db.execute("RENAME TABLE usage_budgets TO eval_unavailable_usage_budgets");
		try {
			assertThatThrownBy(() -> worker(blockingHandler(provider)).process(event(queued)))
				.isInstanceOf(org.springframework.dao.DataAccessException.class);
			assertThat(provider.calls.get()).isZero();
			assertThat(count("usage_reservations", alice.id)).isZero();
			assertThat(jobs.get(alice.id, queued.job().id()).state()).isEqualTo(JobModels.JobState.RUNNING);
			assertThat(jobMapper.steps(alice.id, queued.job().id()).getFirst().resultJson()).isNull();
			var created = alice.write("/api/applications", Map.of("company_name", "Free synthetic business",
				"job_title", "Synthetic role", "stage", "SAVED", "jd_content", "", "resume_content", ""), UUID.randomUUID());
			assertStatus(created, 201);
			assertStatus(alice.get("/api/applications/" + json.readTree(created.body()).get("id").asString()), 200);
		} finally { db.execute("RENAME TABLE eval_unavailable_usage_budgets TO usage_budgets"); }
		expire(queued.job().id());
		assertThat(jobs.recover(queued.job().id())).isTrue();
		due(queued.job().id());
		assertThat(worker(blockingHandler(provider)).process(event(queued)).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		assertThat(provider.calls.get()).isEqualTo(1);
	}

	@Test void expiredLeaseCannotPublishAfterItsReplacementButBothRealInvocationsRemainAccounted() throws Exception {
		var asset = ready(alice, 1);
		var queued = submit(asset, Scenario.SUCCESS);
		var barrier = new BlockingProvider();
		UUID checkpoint;
		EvidenceModels.Document accepted;
		try (var pool = Executors.newSingleThreadExecutor()) {
			var old = pool.submit(() -> worker(blockingHandler(barrier)).process(event(queued)));
			try {
				assertThat(barrier.entered.await(10, TimeUnit.SECONDS)).isTrue();
				assertCode(() -> evidence.importParse(alice.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, parses.get(alice.id, queued.id()), 0)),
					"PARSING_NOT_COMPLETE");
				expire(queued.job().id());
				assertThat(jobs.recover(queued.job().id())).isTrue();
				due(queued.job().id());
				assertThat(worker(handler).process(event(parses.get(alice.id, queued.id()))).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
				checkpoint = jobMapper.steps(alice.id, queued.job().id()).getFirst().resultId();
				accepted = evidence.importParse(alice.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, parses.get(alice.id, queued.id()), 0));
				assertThat(parses.get(alice.id, queued.id()).usage().unknownMicros()).isEqualTo(1_000_000);
			} finally { barrier.release.countDown(); }
			assertThat(old.get(15, TimeUnit.SECONDS).persistence()).isEqualTo(JobModels.FinishStatus.STALE);
		}
		var completed = parses.get(alice.id, queued.id());
		assertThat(completed.job().steps().getFirst().resultId()).isEqualTo(checkpoint);
		assertThat(completed.usage().calls()).isEqualTo(2);
		assertThat(completed.usage().settledMicros()).isEqualTo(2_000_000);
		assertThat(completed.result().reservationId()).isNotNull();
		assertThat(evidence.get(alice.id, asset.id()).document()).isEqualTo(accepted);
		assertThat(count("evidence_revisions", alice.id)).isEqualTo(1);
	}

	@Test void globalBudgetAtomicallyAdmitsOnlyOneOfTwoCompetingOwners() throws Exception {
		var firstAsset = ready(alice, 100);
		var secondAsset = ready(bob, 100);
		var first = submit(firstAsset, Scenario.SUCCESS);
		var second = parses.create(bob.id, secondAsset.id(), UUID.randomUUID(), create(secondAsset));
		var key = "demo:global:" + jobMapper.now().atOffset(ZoneOffset.UTC).toLocalDate();
		usageMapper.ensure(key, null, UsageBudgetRules.GLOBAL_LIMIT, 2000);
		db.update("UPDATE usage_budgets SET settled_micros=? WHERE budget_key=?", UsageBudgetRules.GLOBAL_LIMIT - 100_000_000, key);
		var firstProvider = new CountingProvider();
		var secondProvider = new CountingProvider();
		var outcomes = concurrent(() -> worker(blockingHandler(firstProvider)).process(event(first)),
			() -> worker(blockingHandler(secondProvider)).process(event(second)));
		assertThat(outcomes).filteredOn(item -> item.failure() == null).hasSize(1);
		assertThat(outcomes).filteredOn(item -> item.failure() == JobModels.Failure.PERMANENT_FAILURE).hasSize(1);
		assertThat(db.queryForObject("SELECT settled_micros FROM usage_budgets WHERE budget_key=?", Long.class, key)).isEqualTo(UsageBudgetRules.GLOBAL_LIMIT);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_reservations", Integer.class)).isEqualTo(1);
		assertThat(List.of(parses.get(alice.id, first.id()), parses.get(bob.id, second.id())))
			.filteredOn(item -> item.problem() == Problem.BUDGET_EXCEEDED).hasSize(1);
		assertThat(List.of(firstProvider.calls.get(), secondProvider.calls.get())).containsExactlyInAnyOrder(1, 0);
		assertThat(firstProvider.calls.get()).isEqualTo(outcomes.getFirst().failure() == null ? 1 : 0);
		assertThat(secondProvider.calls.get()).isEqualTo(outcomes.getLast().failure() == null ? 1 : 0);
	}

	@Test void ownerDailyBudgetCannotBeBypassedByStartingAnotherAssetOrRequest() throws Exception {
		var first = submit(ready(alice, 100), Scenario.SUCCESS);
		var second = submit(ready(alice, 100), Scenario.SUCCESS);
		var day = jobMapper.now().atOffset(ZoneOffset.UTC).toLocalDate();
		var key = "demo:owner:" + alice.id + ":" + day;
		usageMapper.ensure(key, alice.id, UsageBudgetRules.OWNER_LIMIT, 200);
		db.update("UPDATE usage_budgets SET settled_micros=? WHERE budget_key=?", UsageBudgetRules.OWNER_LIMIT - 100_000_000, key);
		var firstProvider = new CountingProvider();
		var secondProvider = new CountingProvider();
		var outcomes = concurrent(() -> worker(blockingHandler(firstProvider)).process(event(first)),
			() -> worker(blockingHandler(secondProvider)).process(event(second)));
		assertThat(outcomes).filteredOn(item -> item.failure() == null).hasSize(1);
		assertThat(count("usage_reservations", alice.id)).isEqualTo(1);
		assertThat(db.queryForObject("SELECT held_micros+settled_micros FROM usage_budgets WHERE budget_key=?", Long.class, key))
			.isEqualTo(UsageBudgetRules.OWNER_LIMIT);
		assertThat(List.of(firstProvider.calls.get(), secondProvider.calls.get())).containsExactlyInAnyOrder(1, 0);
		assertThat(firstProvider.calls.get()).isEqualTo(outcomes.getFirst().failure() == null ? 1 : 0);
		assertThat(secondProvider.calls.get()).isEqualTo(outcomes.getLast().failure() == null ? 1 : 0);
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

	@Test void evidenceRequiresCompleteConsentedOwnedSourceAndFreshVersionsOverHttp() throws Exception {
		var asset = ready(alice, 2);
		var pending = submit(asset, Scenario.SUCCESS);
		var path = "/api/assets/" + asset.id() + "/evidence";
		assertThat(json.readTree(alice.get(path).body()).get("document").isNull()).isTrue();
		assertThat(count("evidence_documents", alice.id)).isZero();
		assertStatus(alice.write(path, evidenceInput(asset, pending, 0), UUID.randomUUID()), 409);
		assertStatus(bob.write(path, evidenceInput(asset, pending, 0), UUID.randomUUID()), 404);
		worker(handler).process(event(pending));
		var complete = parses.get(alice.id, pending.id());
		var input = evidenceInput(asset, complete, 0);
		assertStatus(alice.write(path, new EvidenceModels.Import(complete.id(), asset.version(), complete.job().version(), 0L, false), UUID.randomUUID()), 400);
		assertStatus(alice.write(path, new EvidenceModels.Import(complete.id(), asset.version() - 1, complete.job().version(), 0L, true), UUID.randomUUID()), 409);
		assertStatus(alice.write(path, new EvidenceModels.Import(complete.id(), asset.version(), complete.job().version() - 1, 0L, true), UUID.randomUUID()), 409);
		assertStatus(alice.send("POST", path, json.writeValueAsBytes(input), Map.of("Content-Type", "application/json",
			"X-CSRF-TOKEN", "invalid", "Idempotency-Key", UUID.randomUUID().toString())), 403);
		assertStatus(bob.send("POST", path, json.writeValueAsBytes(input), Map.of("Content-Type", "application/json",
			"X-CSRF-TOKEN", bob.csrf(), "Idempotency-Key", UUID.randomUUID().toString(), "X-Expected-User", alice.id.toString())), 401);
		var imported = evidenceDocument(alice.write(path, input, UUID.randomUUID()), 201);
		assertThat(imported.items()).hasSize(2).allSatisfy(item -> assertThat(item.locator().available()).isFalse());
		assertThat(imported.revision().simulated()).isTrue();
		assertThat(imported.revision().processorVersion()).isEqualTo("demo-v1");
		assertThat(imported.revision().sourceSha256()).isEqualTo(asset.media().sha256());
		assertStatus(bob.get(path), 404);
		assertStatus(bob.get(path + "/revisions"), 404);
		assertStatus(bob.get("/api/evidence/" + imported.items().getFirst().id() + "?revision=" + imported.revision().id()), 404);
		assertStatus(alice.get("/api/evidence/" + imported.items().getFirst().id()), 400);
		assertStatus(alice.get(path + "/revisions?cursor=invalid"), 400);
		assertThat(count("evidence_documents", alice.id)).isEqualTo(1);
		assertThat(count("evidence_revisions", alice.id)).isEqualTo(1);
	}

	@Test void evidenceStableIdentitiesAndReplayNeverOverwriteLaterManualRevisions() throws Exception {
		var asset = ready(alice, 2);
		var source = completed(alice, asset);
		var importKey = UUID.randomUUID();
		var first = evidence.importParse(alice.id, asset.id(), importKey, evidenceInput(asset, source, 0));
		var id = first.items().getFirst().id();
		var key = UUID.randomUUID();
		var edit = new EvidenceModels.Edit(1L, "Manual correction without real-source claims", false, "Corrected wording");
		var second = evidenceDocument(alice.write("/api/evidence/" + id + "/revisions", edit, key), 201);
		var third = evidence.edit(alice.id, id, UUID.randomUUID(), new EvidenceModels.Edit(2L, "Newer correction", false, "Reviewed again"));
		var replay = evidence.edit(alice.id, id, key, edit);
		assertThat(replay.revision().id()).isEqualTo(second.revision().id());
		assertThat(replay.revision().current()).isFalse();
		assertThat(replay.currentVersion()).isEqualTo(3);
		assertThat(replay.items().getFirst().text()).isEqualTo(edit.text());
		assertThat(third.items()).extracting(EvidenceModels.Fragment::id).containsExactlyElementsOf(first.items().stream().map(EvidenceModels.Fragment::id).toList());
		assertThat(third.items().getLast()).isEqualTo(first.items().getLast());
		assertThat(third.revision().simulated()).isTrue();
		assertThat(third.revision().previousId()).isEqualTo(second.revision().id());
		assertThat(evidence.get(alice.id, asset.id()).document().items().getFirst().text()).isEqualTo("Newer correction");
		assertThat(evidence.reference(alice.id, id, first.revision().id()).item().text()).isEqualTo(first.items().getFirst().text());
		assertThat(evidence.reference(alice.id, id, first.revision().id()).revision().current()).isFalse();
		assertThat(evidence.importParse(alice.id, asset.id(), importKey, evidenceInput(asset, source, 0)).revision().id()).isEqualTo(first.revision().id());
		assertThat(evidence.importParse(alice.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, source, 3)).revision().id()).isEqualTo(third.revision().id());
		assertCode(() -> evidence.edit(alice.id, id, key, new EvidenceModels.Edit(1L, "Other request", false, "Changed")), "IDEMPOTENCY_CONFLICT");
		assertCode(() -> evidence.edit(alice.id, id, UUID.randomUUID(), new EvidenceModels.Edit(3L, "Newer correction", false, "No content change")), "EVIDENCE_NO_CHANGE");
		assertStatus(alice.write("/api/evidence/" + id + "/revisions",
			new EvidenceModels.Edit(3L, "\u00a0", false, "Reject browser-blank text"), UUID.randomUUID()), 422);
		assertThat(count("evidence_revisions", alice.id)).isEqualTo(3);
		var page = evidence.history(alice.id, asset.id(), null, 2);
		assertThat(page.items()).extracting(EvidenceModels.Revision::version).containsExactly(3L, 2L);
		assertThat(evidence.history(alice.id, asset.id(), page.nextCursor(), 2).items()).extracting(EvidenceModels.Revision::version).containsExactly(1L);
		assertThat(parses.get(alice.id, source.id()).result()).isEqualTo(source.result());
	}

	@Test void evidenceSwitchingBackToAnOlderParseDoesNotReviveItsOldReference() {
		var asset = ready(alice, 1);
		var one = completed(alice, asset);
		var first = evidence.importParse(alice.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, one, 0));
		var two = completed(alice, asset);
		var second = evidence.importParse(alice.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, two, 1));
		assertThat(second.items().getFirst().id()).isNotEqualTo(first.items().getFirst().id());
		assertCode(() -> evidence.edit(alice.id, first.items().getFirst().id(), UUID.randomUUID(),
			new EvidenceModels.Edit(2L, "Must not edit old source", false, "Old source")), "EVIDENCE_OUTDATED");
		var restored = evidence.importParse(alice.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, one, 2));
		assertThat(restored.items()).isEqualTo(first.items());
		assertThat(restored.revision().version()).isEqualTo(3);
		assertThat(evidence.reference(alice.id, first.items().getFirst().id(), first.revision().id()).revision().current()).isFalse();
		assertThat(evidence.reference(alice.id, first.items().getFirst().id(), restored.revision().id()).revision().current()).isTrue();
		assertCode(() -> evidence.reference(alice.id, second.items().getFirst().id(), restored.revision().id()), "NOT_FOUND");
	}

	@Test void evidenceSearchFiltersScopeCurrentSourceAndUnknownBeforePaginationAndTreatsWildcardsLiterally() throws Exception {
		var asset = ready(alice, 2);
		var first = importCompleted(alice, asset);
		var id = first.items().getFirst().id();
		evidence.edit(alice.id, id, UUID.randomUUID(), new EvidenceModels.Edit(1L, "legacy-word", false, "Earlier version"));
		evidence.edit(alice.id, id, UUID.randomUUID(), new EvidenceModels.Edit(2L, "needle_100%!", false, "Literal markers"));
		evidence.edit(alice.id, first.items().getLast().id(), UUID.randomUUID(), new EvidenceModels.Edit(3L, "needleX100Y!", false, "Not the literal match"));
		for (var query : List.of("needle_100%!", "_", "%")) {
			assertThat(evidence.search(alice.id, alice.application, alice.interview, query, null, 1).items())
				.extracting(EvidenceModels.Reference::id).containsExactly(id);
		}
		assertThat(evidence.search(alice.id, alice.application, alice.interview, "legacy-word", null, 20).items()).isEmpty();
		var sameRound = importCompleted(alice, ready(alice, 1));
		evidence.edit(alice.id, sameRound.items().getFirst().id(), UUID.randomUUID(), new EvidenceModels.Edit(1L, "needle_100%!", false, "Second source"));
		var otherRound = UUID.randomUUID();
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Other synthetic round','COMPLETED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
			otherRound.toString(), alice.id.toString(), alice.application.toString());
		var outside = importCompleted(alice, ready(alice, 1, otherRound));
		evidence.edit(alice.id, outside.items().getFirst().id(), UUID.randomUUID(), new EvidenceModels.Edit(1L, "needle_100%!", false, "Excluded round"));
		var foreign = importCompleted(bob, ready(bob, 1));
		evidence.edit(bob.id, foreign.items().getFirst().id(), UUID.randomUUID(), new EvidenceModels.Edit(1L, "needle_100%!", false, "Excluded owner"));
		var page1 = evidence.search(alice.id, alice.application, alice.interview, "needle_100%!", null, 1);
		assertThat(page1.items()).hasSize(1);
		assertThat(page1.nextCursor()).isNotNull();
		var page2 = evidence.search(alice.id, alice.application, alice.interview, "needle_100%!", page1.nextCursor(), 1);
		assertThat(page2.items()).hasSize(1);
		assertThat(page2.nextCursor()).isNull();
		assertThat(List.of(page1.items().getFirst().id(), page2.items().getFirst().id()))
			.containsExactlyInAnyOrder(id, sameRound.items().getFirst().id());
		evidence.edit(alice.id, id, UUID.randomUUID(), new EvidenceModels.Edit(4L, "", true, "Cannot confirm"));
		assertThat(evidence.search(alice.id, alice.application, alice.interview, "needle_100%!", null, 20).items()).hasSize(1);
		assertStatus(bob.get("/api/applications/" + alice.application + "/interviews/" + alice.interview + "/evidence?q=needle"), 404);
		assertStatus(alice.get("/api/applications/" + alice.application + "/interviews/" + alice.interview + "/evidence?limit=0"), 400);
	}

	@Test void evidenceSameKeyImportsAndConcurrentCasEditsDoNotDuplicateOrLoseARevision() throws Exception {
		var asset = ready(alice, 1);
		var source = completed(alice, asset);
		var key = UUID.randomUUID();
		var same = concurrent(() -> evidence.importParse(alice.id, asset.id(), key, evidenceInput(asset, source, 0)),
			() -> evidence.importParse(alice.id, asset.id(), key, evidenceInput(asset, source, 0)));
		assertThat(same.getFirst().revision().id()).isEqualTo(same.getLast().revision().id());
		var id = same.getFirst().items().getFirst().id();
		var outcomes = concurrent(() -> evidenceEditOutcome(id, "First edit"), () -> evidenceEditOutcome(id, "Second edit"));
		assertThat(outcomes).containsExactlyInAnyOrder("saved", "VERSION_CONFLICT");
		assertThat(count("evidence_documents", alice.id)).isEqualTo(1);
		assertThat(count("evidence_fragments", alice.id)).isEqualTo(1);
		assertThat(count("evidence_revisions", alice.id)).isEqualTo(2);
		assertThat(count("evidence_bodies", alice.id)).isEqualTo(2);
		assertThat(evidence.get(alice.id, asset.id()).document().revision().version()).isEqualTo(2);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM idempotency_records WHERE owner_id=? AND operation='EDIT_EVIDENCE'", Integer.class, alice.id.toString())).isEqualTo(1);
	}

	@Test void evidenceImportAndEditRollBackEveryProjectionRowCounterAndSubmissionKey() {
		var asset = ready(alice, 1);
		var source = completed(alice, asset);
		var key = UUID.randomUUID();
		long before = count("idempotency_records", alice.id);
		var tx = new TransactionTemplate(transactions);
		tx.executeWithoutResult(status -> {
			evidence.importParse(alice.id, asset.id(), key, evidenceInput(asset, source, 0));
			assertThat(count("evidence_bodies", alice.id)).isEqualTo(1);
			status.setRollbackOnly();
		});
		for (var table : List.of("evidence_documents", "evidence_revisions", "evidence_fragments", "evidence_bodies")) {
			assertThat(count(table, alice.id)).isZero();
		}
		assertThat(count("idempotency_records", alice.id)).isEqualTo(before);
		var first = evidence.importParse(alice.id, asset.id(), key, evidenceInput(asset, source, 0));
		tx.executeWithoutResult(status -> {
			evidence.edit(alice.id, first.items().getFirst().id(), UUID.randomUUID(), new EvidenceModels.Edit(1L, "Rolled back", false, "Rollback"));
			status.setRollbackOnly();
		});
		assertThat(evidence.get(alice.id, asset.id()).document()).isEqualTo(first);
		assertThat(count("evidence_revisions", alice.id)).isEqualTo(1);
		assertThat(count("idempotency_records", alice.id)).isEqualTo(before + 1);
		assertThat(parses.get(alice.id, source.id())).isEqualTo(source);
	}

	@Test void evidenceEditAndDeleteSerializeAndEveryHistoricalBodyReadStopsAtTheTombstone() throws Exception {
		var asset = ready(alice, 1);
		var first = importCompleted(alice, asset);
		var id = first.items().getFirst().id();
		var outcomes = concurrent(() -> {
			try { evidence.edit(alice.id, id, UUID.randomUUID(), new EvidenceModels.Edit(1L, "Concurrent edit", false, "Racing deletion")); return "saved"; }
			catch (AppException failure) { assertThat(failure.code()).isEqualTo("NOT_FOUND"); return "deleted-first"; }
		}, () -> {
			assets.delete(alice.id, asset.id(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version())); return "deleted";
		});
		assertThat(outcomes).contains("deleted");
		var path = "/api/assets/" + asset.id() + "/evidence";
		assertStatus(alice.get(path), 404);
		assertStatus(alice.get(path + "/revisions"), 404);
		assertStatus(alice.get(path + "/revisions/" + first.revision().id()), 404);
		assertStatus(alice.get("/api/evidence/" + id + "?revision=" + first.revision().id()), 404);
		assertThat(evidence.search(alice.id, alice.application, alice.interview, null, null, 20).items()).isEmpty();
		assertThat(count("evidence_bodies", alice.id)).isGreaterThanOrEqualTo(1);
	}

	@Test void evidenceImportReallyWaitsForAnUncommittedDeletionAndCannotPublishBehindIt() throws Exception {
		var asset = ready(alice, 1);
		var source = completed(alice, asset);
		var locked = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var deletion = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
				originalMapper.lock(alice.id, asset.id());
				assets.delete(alice.id, asset.id(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version()));
				locked.countDown();
				try { assertThat(release.await(15, TimeUnit.SECONDS)).isTrue(); }
				catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
			}));
			try {
				assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
				var importing = pool.submit(() -> {
					try { evidence.importParse(alice.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, source, 0)); return "imported"; }
					catch (AppException failure) { return failure.code(); }
				});
				var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
				int waits;
				do {
					waits = db.queryForObject("""
						SELECT COUNT(*) FROM information_schema.processlist
						WHERE DB=DATABASE() AND COMMAND='Query' AND ID<>CONNECTION_ID()
						AND INFO LIKE '%FROM assets%FOR UPDATE%' AND INFO LIKE ?
						""", Integer.class, "%" + asset.id() + "%");
					if (waits == 0) Thread.sleep(40);
				} while (waits == 0 && System.nanoTime() < deadline);
				assertThat(waits).isGreaterThan(0);
				var incompleteWhileHeld = !importing.isDone();
				assertThat(incompleteWhileHeld).isTrue();
				release.countDown();
				deletion.get(10, TimeUnit.SECONDS);
				var outcome = importing.get(10, TimeUnit.SECONDS);
				assertThat(outcome).isEqualTo("NOT_FOUND");
				assertThat(count("evidence_documents", alice.id)).isZero();
				var keys = db.queryForObject("SELECT COUNT(*) FROM idempotency_records WHERE owner_id=? AND operation='IMPORT_EVIDENCE'", Integer.class, alice.id.toString());
				assertThat(keys).isZero();
				Files.writeString(Path.of("target/evidence-lock-evidence.json"), json.writeValueAsString(Map.of(
					"schema", db.queryForObject("SELECT DATABASE()", String.class), "asset", asset.id(),
					"active_for_update_queries_on_held_asset", waits, "observer_connection_excluded", true,
					"import_incomplete_before_release", incompleteWhileHeld, "after_deletion_commit", outcome,
					"remaining_import_keys", keys)));
			} finally { release.countDown(); }
		}
	}

	@Test void evidenceInvalidatedParsingAndVerificationInputsDisappearBeforeSearchPagination() {
		var asset = ready(alice, 1);
		var source = completed(alice, asset);
		var first = evidence.importParse(alice.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, source, 0));
		jobs.invalidateInput(alice.id, source.job().inputSnapshotId(), source.job().inputRevision());
		assertCode(() -> evidence.get(alice.id, asset.id()), "EVIDENCE_SOURCE_UNAVAILABLE");
		assertCode(() -> evidence.reference(alice.id, first.items().getFirst().id(), first.revision().id()), "EVIDENCE_SOURCE_UNAVAILABLE");
		assertThat(evidence.search(alice.id, alice.application, alice.interview, null, null, 1).items()).isEmpty();
		var other = ready(alice, 1);
		importCompleted(alice, other);
		assertThat(evidence.search(alice.id, alice.application, alice.interview, null, null, 1).items()).hasSize(1);
		jobs.invalidateInput(alice.id, other.verification().inputSnapshotId(), other.verification().inputRevision());
		assertCode(() -> evidence.get(alice.id, other.id()), "ORIGINAL_NOT_AVAILABLE");
		assertThat(evidence.search(alice.id, alice.application, alice.interview, null, null, 1).items()).isEmpty();
	}

	@Test void evidenceForeignKeysDemoConstraintAndContentDigestRejectCrossSourceAndCorruptBodies() throws Exception {
		var first = importCompleted(alice, ready(alice, 1));
		var other = importCompleted(bob, ready(bob, 1));
		assertThatThrownBy(() -> db.update("UPDATE evidence_bodies SET evidence_id=? WHERE revision_id=?",
			other.items().getFirst().id().toString(), first.revision().id().toString())).isInstanceOf(DataIntegrityViolationException.class);
		assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(() -> db.update(
			"UPDATE evidence_revisions SET simulated=FALSE WHERE id=?", first.revision().id().toString()))
			.satisfies(failure -> {
				Assertions.assertNotNull(failure.getSQLException());
				assertThat(failure.getSQLException().getErrorCode()).isEqualTo(3819);
				assertThat(failure.getSQLException().getMessage()).contains("ck_evidence_revision_origin");
			});
		db.update("UPDATE evidence_bodies SET content='corrupt replacement' WHERE revision_id=?", first.revision().id().toString());
		assertThatThrownBy(() -> evidence.get(alice.id, first.assetId())).isInstanceOf(IllegalStateException.class)
			.hasMessage("Evidence revision contents changed");
		var failed = alice.get("/api/assets/" + first.assetId() + "/evidence");
		assertStatus(failed, 500);
		assertThat(new String(failed.body(), StandardCharsets.UTF_8)).doesNotContain("corrupt replacement");
	}

	@Test void evidenceWholeDocumentLimitAcceptsExactlyTwentyThousandAndRollsBackTheNextCharacter() throws Exception {
		var asset = ready(alice, 11);
		var first = importCompleted(alice, asset);
		var last = first.items().getLast().id();
		var current = evidence.edit(alice.id, last, UUID.randomUUID(), new EvidenceModels.Edit(1L, "", true, "Unknown final fragment"));
		for (int index = 0; index < 10; index++) {
			current = evidence.edit(alice.id, first.items().get(index).id(), UUID.randomUUID(),
				new EvidenceModels.Edit(current.revision().version(), "a".repeat(2000), false, "Bounded correction"));
		}
		assertThat(current.items().stream().mapToInt(item -> item.text().length()).sum()).isEqualTo(20000);
		var keys = count("idempotency_records", alice.id);
		assertStatus(alice.write("/api/evidence/" + last + "/revisions",
			new EvidenceModels.Edit(current.revision().version(), "a", false, "Would exceed total"), UUID.randomUUID()), 422);
		assertThat(evidence.get(alice.id, asset.id()).document()).isEqualTo(current);
		assertThat(count("idempotency_records", alice.id)).isEqualTo(keys);
	}

	@Test void purgeDeletesAllEvidenceVersionsAndPrivateCheckpointsWithoutReleasingUnknownUsage() throws Exception {
		var asset = ready(alice, 2);
		var source = submit(asset, Scenario.SUCCESS);
		var acceptedLease = claim(source);
		var acceptedBody = handler.execute(acceptedLease);
		assertThat(jobs.complete(acceptedLease, acceptedBody)).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var document = evidence.importParse(alice.id, asset.id(), UUID.randomUUID(),
			evidenceInput(asset, parses.get(alice.id, source.id()), 0));
		evidence.edit(alice.id, document.items().getFirst().id(), UUID.randomUUID(),
			new EvidenceModels.Edit(1L, "Synthetic private correction", false, "Synthetic private reason"));
		evidence.edit(alice.id, document.items().getFirst().id(), UUID.randomUUID(),
			new EvidenceModels.Edit(2L, "Synthetic newer private correction", false, "Synthetic second private reason"));
		var unknown = submit(asset, Scenario.TIMEOUT_UNKNOWN);
		finishAutomatic(unknown);
		assertThat(usage.summary(alice.id, unknown.id()).unknownMicros()).isEqualTo(6_000_000);
		var untouched = importCompleted(alice, ready(alice, 1));
		var otherOwner = importCompleted(bob, ready(bob, 1));
		var ledger = db.queryForList("SELECT * FROM usage_reservations ORDER BY id");
		var budgets = db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key");
		assertThat(ledger).anySatisfy(row -> assertThat(row.get("state")).isEqualTo("UNKNOWN"));
		var key = UUID.randomUUID();
		var deleting = assets.delete(alice.id, asset.id(), key, new AssetModels.VersionInput(asset.version()));
		var derived = originalMapper.derivedJobs(alice.id, asset.id(), deleting.cleanup().id());
		assertThat(derived).contains(asset.verification().id(), source.job().id(), unknown.job().id());
		assertThat(db.queryForObject("SELECT COUNT(*) FROM evidence_bodies WHERE document_id=?", Integer.class,
			document.id().toString())).isEqualTo(6);
		assertStatus(alice.get("/api/assets/" + asset.id() + "/evidence/revisions/" + document.revision().id()), 404);
		var lease = originalDeletion(deleting);
		var partial = assets.get(alice.id, asset.id());
		assertThat(partial.deletion().originalErased()).isTrue();
		assertThat(partial.deletion().derivedPurged()).isFalse();
		assertThat(partial.state()).isEqualTo(AssetModels.State.DELETING);
		var proof = assets.purgeDerived(lease);
		assertThat(assets.get(alice.id, asset.id()).state()).isEqualTo(AssetModels.State.DELETING);
		assertThat(jobs.complete(lease, json.writeValueAsString(proof))).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var erased = assets.get(alice.id, asset.id());
		assertThat(erased.state()).isEqualTo(AssetModels.State.DELETED);
		assertThat(erased.fileName()).isEqualTo("已删除素材");
		assertThat(erased.declaredContentType()).isNull();
		assertThat(assets.delete(alice.id, asset.id(), key, new AssetModels.VersionInput(asset.version()))).isEqualTo(erased);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM evidence_bodies WHERE document_id=?", Integer.class,
			document.id().toString())).isZero();
		for (var table : List.of("evidence_revisions", "evidence_fragments", "evidence_documents")) {
			assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=? AND asset_id=?", Integer.class,
				alice.id.toString(), asset.id().toString())).isZero();
		}
		for (var id : derived) {
			var job = jobs.get(alice.id, id);
			assertThat(job.inputAvailable()).isFalse();
			assertThat(jobMapper.input(alice.id, job.inputSnapshotId()).content()).isEqualTo("{\"purged\":true}");
			assertThat(jobMapper.steps(alice.id, id)).allSatisfy(step ->
				assertThat(step.resultJson()).isEqualTo(step.state() == JobModels.StepState.COMPLETED ? "{\"purged\":true}" : null));
		}
		assertThat(jobs.complete(acceptedLease, acceptedBody)).isEqualTo(JobModels.FinishStatus.STALE);
		assertThat(jobs.complete(acceptedLease, "{\"purged\":true}")).isEqualTo(JobModels.FinishStatus.STALE);
		assertThat(mapper.row(alice.id, source.id()).mediaJson()).isEqualTo("{\"purged\":true}");
		assertThat(mapper.row(alice.id, unknown.id()).mediaJson()).isEqualTo("{\"purged\":true}");
		assertThat(db.queryForList("SELECT * FROM usage_reservations ORDER BY id")).isEqualTo(ledger);
		assertThat(db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key")).isEqualTo(budgets);
		assertThat(usage.summary(alice.id, unknown.id()).unknownMicros()).isEqualTo(6_000_000);
		assertThat(evidence.get(alice.id, untouched.assetId()).document()).isEqualTo(untouched);
		assertThat(evidence.get(bob.id, otherOwner.assetId()).document()).isEqualTo(otherOwner);
		assertCode(() -> evidence.reference(alice.id, document.items().getFirst().id(), document.revision().id()), "NOT_FOUND");
		assertThat(evidence.search(alice.id, alice.application, alice.interview, "Synthetic private", null, 20).items()).isEmpty();
	}

	@Test void derivedCleanupRollsBackAsOneTransactionAndAnExpiredLeaseCannotMarkItComplete() {
		var asset = ready(alice, 1);
		var document = importCompleted(alice, asset);
		var deleting = assets.delete(alice.id, asset.id(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version()));
		var lease = originalDeletion(deleting);
		var inputs = db.queryForList("SELECT id,content,revision,available FROM job_input_snapshots WHERE owner_id=? ORDER BY id", alice.id.toString());
		new TransactionTemplate(transactions).executeWithoutResult(status -> {
			assets.purgeDerived(lease);
			assertThat(count("evidence_bodies", alice.id)).isZero();
			assertThat(assets.get(alice.id, asset.id()).deletion().derivedPurged()).isTrue();
			status.setRollbackOnly();
		});
		assertThat(count("evidence_bodies", alice.id)).isEqualTo(1);
		assertThat(evidenceMapper.revision(alice.id, document.revision().id())).isNotNull();
		assertThat(db.queryForList("SELECT id,content,revision,available FROM job_input_snapshots WHERE owner_id=? ORDER BY id",
			alice.id.toString())).isEqualTo(inputs);
		assertThat(assets.get(alice.id, asset.id()).fileName()).isEqualTo("synthetic.pdf");
		assertThat(assets.get(alice.id, asset.id()).deletion().derivedPurged()).isFalse();
		expire(deleting.cleanup().id());
		assertThatThrownBy(() -> assets.purgeDerived(lease)).isInstanceOf(JobWorker.WorkFailure.class);
		assertThat(count("evidence_bodies", alice.id)).isEqualTo(1);
		assertThat(assets.get(alice.id, asset.id()).deletion().derivedPurged()).isFalse();
		assertThat(jobs.recover(deleting.cleanup().id())).isTrue();
		due(deleting.cleanup().id());
		var replacement = cleanupLease(deleting);
		assertThat(replacement.generation()).isGreaterThan(lease.generation());
		assertThat(jobs.complete(replacement, json.writeValueAsString(assets.purgeDerived(replacement))))
			.isEqualTo(JobModels.FinishStatus.COMMITTED);
		assertThat(assets.get(alice.id, asset.id()).state()).isEqualTo(AssetModels.State.DELETED);
		assertThat(count("evidence_bodies", alice.id)).isZero();
	}

	private JobModels.Lease originalDeletion(AssetModels.View deleting) {
		var lease = cleanupLease(deleting);
		assertThat(lease.stepName()).isEqualTo("asset.cleanup");
		assertThat(jobs.complete(lease, json.writeValueAsString(new AssetModels.Cleanup(deleting.id(),
			UploadPolicy.CLEANUP_STRATEGY, 0L, true)))).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var purge = cleanupLease(deleting);
		assertThat(purge.stepName()).isEqualTo(AssetService.PURGE_STEP);
		return purge;
	}

	private JobModels.Lease cleanupLease(AssetModels.View deleting) {
		var job = jobs.get(alice.id, deleting.cleanup().id());
		var step = job.steps().stream().filter(item -> item.state() == JobModels.StepState.QUEUED
			|| item.state() == JobModels.StepState.RETRY_WAIT).findFirst().orElseThrow();
		var event = jobMapper.envelope(job.dispatches().stream().filter(item -> item.stepId().equals(step.id())
			&& item.attempt() == step.attempt() + 1).findFirst().orElseThrow().id());
		var claim = jobs.claim(event, UUID.randomUUID());
		assertThat(claim.status()).isEqualTo(JobModels.ClaimStatus.ACQUIRED);
		return claim.lease();
	}

	private EvidenceModels.Document evidenceDocument(HttpResponse<byte[]> response, int status) {
		assertStatus(response, status); return json.readValue(response.body(), EvidenceModels.Document.class);
	}
	private static EvidenceModels.Import evidenceInput(AssetModels.View asset, View source, long version) {
		return new EvidenceModels.Import(source.id(), asset.version(), source.job().version(), version, true);
	}
	private View completed(Client client, AssetModels.View asset) {
		var queued = parses.create(client.id, asset.id(), UUID.randomUUID(), create(asset));
		assertThat(worker(handler).process(event(queued)).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		return parses.get(client.id, queued.id());
	}
	private EvidenceModels.Document importCompleted(Client client, AssetModels.View asset) {
		return evidence.importParse(client.id, asset.id(), UUID.randomUUID(), evidenceInput(asset, completed(client, asset), 0));
	}
	private String evidenceEditOutcome(UUID id, String text) {
		try { evidence.edit(alice.id, id, UUID.randomUUID(), new EvidenceModels.Edit(1L, text, false, "Concurrent correction")); return "saved"; }
		catch (AppException failure) { return failure.code(); }
	}

	private AssetModels.View ready(Client client, int pages) { return ready(client, pages, client.interview); }
	private AssetModels.View ready(Client client, int pages, UUID interview) {
		var fresh = assets.initialize(client.id, UUID.randomUUID(), new AssetModels.Initialize(client.application, interview,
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
	private static final class CountingProvider implements ProviderAdapter {
		final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
		private final DemoProvider delegate = new DemoProvider();
		@Override public UsageModels.Quote quote(AssetModels.Media media) { return delegate.quote(media); }
		@Override public ProviderResult parse(AssetModels.Media media, Scenario scenario, int attempt) {
			calls.incrementAndGet();
			return delegate.parse(media, scenario, attempt);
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
