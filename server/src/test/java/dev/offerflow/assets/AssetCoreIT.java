package dev.offerflow.assets;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.*;
import dev.offerflow.assets.AssetModels.*;
import static org.assertj.core.api.Assertions.*;

/** Real MySQL lifecycle tests; receipts/checkpoints are explicit test inputs, not S3 or media-validation evidence. */
@SpringBootTest
@ActiveProfiles("integration")
class AssetCoreIT {
	private static final String HASH = "a".repeat(64);
	private static final Digest DIGEST = new Digest(HASH, 100);
	@Autowired AssetService assets;
	@Autowired AssetMapper mapper;
	@Autowired JobService jobs;
	@Autowired JobMapper jobMapper;
	@Autowired JdbcTemplate db;
	@Autowired JsonMapper json;
	@Autowired PlatformTransactionManager transactions;
	private final List<UUID> owners = new ArrayList<>();
	private UUID owner;
	private UUID application;
	private UUID interview;

	@BeforeEach
	void fixture() {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("offerflow_test");
		owner = user();
		application = application(owner);
		interview = interview(owner, application);
	}

	@AfterEach
	void cleanup() {
		for (var id : owners) {
			for (var table : List.of("asset_runs", "assets", "outbox_recoveries", "outbox_events", "job_steps",
					"processing_jobs", "job_input_snapshots", "idempotency_records", "interviews", "applications")) {
				db.update("DELETE FROM " + table + " WHERE owner_id=?", id.toString());
			}
			db.update("DELETE FROM users WHERE id=?", id.toString());
		}
	}

	@Test
	void associationOwnerAndIdempotencyArePersistentNotBrowserAssertions() {
		var key = UUID.randomUUID();
		var first = assets.initialize(owner, key, input());
		assertThat(assets.initialize(owner, key, input())).isEqualTo(first);
		assertThat(count("assets")).isEqualTo(1);
		assertThat(first.state()).isEqualTo(State.WAITING_UPLOAD);
		var other = user();
		var otherApplication = application(other);
		var otherInterview = interview(other, otherApplication);
		assertCode(() -> assets.get(other, first.id()), "NOT_FOUND");
		assertCode(() -> assets.beginUpload(other, first.id(), 0), "NOT_FOUND");
		assertCode(() -> assets.delete(other, first.id(), UUID.randomUUID(), new VersionInput(0L)), "NOT_FOUND");
		assertCode(() -> assets.initialize(owner, UUID.randomUUID(), new Initialize(otherApplication, otherInterview,
			"notes.pdf", null, Kind.PDF, 100)), "NOT_FOUND");
		assertCode(() -> assets.initialize(owner, key, new Initialize(application, interview, "other.pdf", null, Kind.PDF, 100)), "IDEMPOTENCY_CONFLICT");
		assertThatThrownBy(() -> db.update("UPDATE assets SET application_id=?,interview_id=? WHERE id=?",
			otherApplication.toString(), otherInterview.toString(), first.id().toString())).isInstanceOf(DataIntegrityViolationException.class);
		assertThat(assets.get(owner, first.id()).applicationId()).isEqualTo(application);
		assertThat(assets.list(owner, application, interview, null, 20).items()).containsExactly(first);
		assertCode(() -> assets.list(other, application, interview, null, 20), "NOT_FOUND");
		var second = assets.initialize(owner, UUID.randomUUID(), input());
		db.update("UPDATE assets SET created_at='2026-01-01 01:02:03.123456' WHERE owner_id=?", owner.toString());
		var page1 = assets.list(owner, application, interview, null, 1);
		assertThat(page1.items()).hasSize(1);
		assertThat(page1.nextCursor()).isNotNull();
		var page2 = assets.list(owner, application, interview, page1.nextCursor(), 1);
		assertThat(page2.items()).hasSize(1);
		assertThat(page2.nextCursor()).isNull();
		assertThat(List.of(page1.items().getFirst().id(), page2.items().getFirst().id())).containsExactlyInAnyOrder(first.id(), second.id());
	}

	@RepeatedTest(2)
	void concurrentInitializeAndCompleteKeepOneIdentityAndOneOutbox() throws Exception {
		var key = UUID.randomUUID();
		var created = concurrent(() -> assets.initialize(owner, key, input()), () -> assets.initialize(owner, key, input()));
		assertThat(created.getFirst().id()).isEqualTo(created.getLast().id());
		var stored = store(created.getFirst());
		var completeKey = UUID.randomUUID();
		var completed = concurrent(
			() -> assets.complete(owner, stored.id(), completeKey, new VersionInput(stored.version())),
			() -> assets.complete(owner, stored.id(), completeKey, new VersionInput(stored.version())));
		assertThat(completed.getFirst().verification().id()).isEqualTo(completed.getLast().verification().id());
		assertThat(count("asset_runs")).isEqualTo(1);
		assertThat(count("processing_jobs")).isEqualTo(1);
		assertThat(count("outbox_events")).isEqualTo(1);
	}

	@Test
	void bodyTokenDigestAndTransportReceiptDoNotMakeAnAssetVerified() {
		var fresh = assets.initialize(owner, UUID.randomUUID(), input());
		assertCode(() -> assets.complete(owner, fresh.id(), UUID.randomUUID(), new VersionInput(0L)), "UPLOAD_NOT_COMPLETE");
		var receiving = assets.beginUpload(owner, fresh.id(), 0);
		assertCode(() -> assets.beginUpload(owner, fresh.id(), 0), "VERSION_CONFLICT");
		assertCode(() -> assets.stageUpload(owner, fresh.id(), UUID.randomUUID(), DIGEST), "UPLOAD_TOKEN_MISMATCH");
		assertCode(() -> assets.stageUpload(owner, fresh.id(), receiving.uploadToken(), new Digest(HASH, 101)), "UPLOAD_LENGTH_MISMATCH");
		assets.stageUpload(owner, fresh.id(), receiving.uploadToken(), DIGEST);
		assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(() ->
			db.update("UPDATE assets SET received_bytes=NULL WHERE owner_id=? AND id=?", owner.toString(), fresh.id().toString()))
			.satisfies(failure -> {
				Assertions.assertNotNull(failure.getSQLException());
				assertThat(failure.getSQLException().getErrorCode()).isEqualTo(3819);
				assertThat(failure.getSQLException().getMessage()).contains("ck_asset_digest");
			});
		assertCode(() -> assets.recordStored(owner, fresh.id(), receiving.uploadToken(), new Digest("b".repeat(64), 100)), "UPLOAD_RECEIPT_MISMATCH");
		var unknown = assets.recordUploadFailure(owner, fresh.id(), receiving.uploadToken(), UploadFailure.REMOTE_UNKNOWN);
		assertThat(unknown.state()).isEqualTo(State.UPLOAD_FAILED);
		assertThat(unknown.canRecoverUpload()).isTrue();
		assertThat(assets.recoverableUpload(owner, fresh.id(), unknown.version()).uploadToken()).isEqualTo(receiving.uploadToken());
		assertCode(() -> assets.recoverableUpload(owner, fresh.id(), unknown.version() - 1), "VERSION_CONFLICT");
		assertCode(() -> assets.recoverableUpload(user(), fresh.id(), unknown.version()), "NOT_FOUND");
		assertThat(unknown.canDownload()).isFalse();
		assertCode(() -> assets.readableOriginal(owner, fresh.id()), "ORIGINAL_NOT_AVAILABLE");
		var stored = assets.recordStored(owner, fresh.id(), receiving.uploadToken(), DIGEST);
		assertThat(stored.state()).isEqualTo(State.WAITING_CONFIRMATION);
		assertThat(stored.media()).isNull();
		assertThat(stored.canDownload()).isFalse();
		assertThat(stored.canRecoverUpload()).isFalse();
		assertCode(() -> assets.recoverableUpload(owner, fresh.id(), stored.version()), "UPLOAD_NOT_RECOVERABLE");
		assertThat(assets.recordStored(owner, fresh.id(), receiving.uploadToken(), DIGEST)).isEqualTo(stored);
	}

	@Test
	void completeAndDeletionRollBackTheirAssetJobOutboxAndIdempotencyChanges() {
		var stored = store(assets.initialize(owner, UUID.randomUUID(), input()));
		var transaction = new TransactionTemplate(transactions);
		var key = UUID.randomUUID();
		transaction.executeWithoutResult(status -> {
			assertThat(assets.complete(owner, stored.id(), key, new VersionInput(stored.version())).state()).isEqualTo(State.QUEUED);
			assertThat(count("asset_runs")).isEqualTo(1);
			assertThat(count("outbox_events")).isEqualTo(1);
			status.setRollbackOnly();
		});
		assertThat(assets.get(owner, stored.id())).isEqualTo(stored);
		for (var table : List.of("asset_runs", "processing_jobs", "job_steps", "job_input_snapshots", "outbox_events")) {
			assertThat(count(table)).isZero();
		}
		assertThat(count("idempotency_records")).isEqualTo(1);
		var queued = assets.complete(owner, stored.id(), key, new VersionInput(stored.version()));
		var lease = claim(queued.verification());
		var version = assets.get(owner, queued.id()).version();
		transaction.executeWithoutResult(status -> {
			assertThat(assets.delete(owner, queued.id(), UUID.randomUUID(), new VersionInput(version)).state()).isEqualTo(State.DELETING);
			assertThat(jobs.get(owner, queued.verification().id()).inputAvailable()).isFalse();
			status.setRollbackOnly();
		});
		assertThat(assets.get(owner, queued.id()).state()).isEqualTo(State.VERIFYING);
		assertThat(jobs.renew(lease)).isTrue();
		assertThat(count("asset_runs")).isEqualTo(1);
		assertThat(count("outbox_events")).isEqualTo(1);
	}

	@Test
	void workerSourceComesFromPersistedOwnerAndBindingNotLeasePayload() {
		var queued = queued();
		var other = user();
		var foreign = UUID.randomUUID();
		var lease = claim(queued.verification());
		var forgedPayload = new JobModels.Lease(lease.event(), lease.workerId(), lease.generation(), lease.stepName(),
			"{\"owner_id\":\"" + other + "\",\"asset_id\":\"" + foreign + "\"}", lease.checkpoints());
		var source = assets.sourceForLease(forgedPayload, Purpose.VERIFY);
		assertThat(source.asset().ownerId()).isEqualTo(owner);
		assertThat(source.asset().id()).isEqualTo(queued.id());
		assertThat(source.asset().sha256()).isEqualTo(HASH);
		assertThatThrownBy(() -> assets.sourceForLease(lease, Purpose.CLEANUP)).isInstanceOf(IllegalStateException.class);
		jobs.complete(lease, verification(queued.id()));
		var ready = assets.get(owner, queued.id());
		assertThat(ready.state()).isEqualTo(State.READY);
		assertThat(assets.readableOriginal(owner, queued.id()).sha256()).isEqualTo(HASH);
		assertCode(() -> assets.readableOriginal(other, queued.id()), "NOT_FOUND");
	}

	@Test
	void malformedOrWronglyBoundCheckpointCannotPublishReadyOrDeletedState() {
		var queued = queued();
		jobs.complete(claim(queued.verification()), verification(UUID.randomUUID()));
		assertThatThrownBy(() -> assets.get(owner, queued.id())).isInstanceOf(IllegalStateException.class);
		var wrongBytes = queued();
		jobs.complete(claim(wrongBytes.verification()), json.writeValueAsString(new Verification(wrongBytes.id(), HASH, true, null,
			new Media(Format.PDF, "b".repeat(64), 100, null, null, null, 1))));
		assertThatThrownBy(() -> assets.readableOriginal(owner, wrongBytes.id())).isInstanceOf(IllegalStateException.class);
		var wrongRun = queued();
		var another = queued();
		jobs.complete(claim(another.verification()), verification(wrongRun.id()));
		db.update("UPDATE assets SET verification_job_id=? WHERE owner_id=? AND id=?",
			another.verification().id().toString(), owner.toString(), wrongRun.id().toString());
		assertThatThrownBy(() -> assets.readableOriginal(owner, wrongRun.id())).isInstanceOf(IllegalStateException.class);

		for (var invalid : List.of("missing-marker", "nonempty", "wrong-asset", "no-fence", "null-size", "missing-size")) {
			var fresh = assets.initialize(owner, UUID.randomUUID(), input());
			var deleting = assets.delete(owner, fresh.id(), UUID.randomUUID(), new VersionInput(fresh.version()));
			var proof = switch (invalid) {
				case "missing-marker" -> new Cleanup(fresh.id(), UploadPolicy.CLEANUP_STRATEGY, 0L, false);
				case "nonempty" -> new Cleanup(fresh.id(), UploadPolicy.CLEANUP_STRATEGY, 1L, true);
				case "wrong-asset" -> new Cleanup(UUID.randomUUID(), UploadPolicy.CLEANUP_STRATEGY, 0L, true);
				case "null-size", "missing-size" -> new Cleanup(fresh.id(), UploadPolicy.CLEANUP_STRATEGY, null, true);
				default -> new Cleanup(fresh.id(), "delete-object-only", 0L, true);
			};
			var content = invalid.equals("missing-size")
				? json.writeValueAsString(java.util.Map.of("asset_id", fresh.id(), "strategy", UploadPolicy.CLEANUP_STRATEGY, "marker_present", true))
				: json.writeValueAsString(proof);
			jobs.complete(claim(deleting.cleanup()), content);
			assertThatThrownBy(() -> assets.get(owner, fresh.id())).isInstanceOf(IllegalStateException.class);
		}
	}

	@Test
	void rejectedMediaIsNotAProcessingSuccessAndCannotBeRetriedAsTheSameBytes() {
		var queued = queued();
		jobs.complete(claim(queued.verification()), json.writeValueAsString(new Verification(queued.id(), HASH, false, Problem.TYPE_MISMATCH, null)));
		var rejected = assets.get(owner, queued.id());
		assertThat(rejected.state()).isEqualTo(State.REJECTED);
		assertThat(rejected.canDownload()).isFalse();
		assertThat(rejected.canRetry()).isFalse();
		assertCode(() -> assets.retry(owner, queued.id(), UUID.randomUUID(), new VersionInput(rejected.version())), "ASSET_NOT_RETRYABLE");
	}

	@RepeatedTest(2)
	void deleteAndVerificationRaceNeverReopensOriginalAccess() throws Exception {
		var queued = queued();
		var lease = claim(queued.verification());
		var result = verification(queued.id());
		concurrent(
			() -> assets.delete(owner, queued.id(), UUID.randomUUID(), new VersionInput(queued.version())).state().name(),
			() -> jobs.complete(lease, result).name());
		var deleting = assets.get(owner, queued.id());
		assertThat(deleting.state()).isEqualTo(State.DELETING);
		assertThat(deleting.canDownload()).isFalse();
		assertThat(deleting.verification().inputAvailable()).isFalse();
		assertThat(jobs.complete(lease, result)).isEqualTo(JobModels.FinishStatus.STALE);
		assertCode(() -> assets.readableOriginal(owner, queued.id()), "ORIGINAL_NOT_AVAILABLE");
		var cleanupLease = claim(deleting.cleanup());
		assertThat(assets.sourceForLease(cleanupLease, Purpose.CLEANUP).asset().deleteRequestedAt()).isNotNull();
		jobs.complete(cleanupLease, cleanup(queued.id()));
		assertThat(assets.get(owner, queued.id()).deletion().originalErased()).isTrue();
		assertThat(assets.get(owner, queued.id()).deletion().derivedPurged()).isFalse();
		assertThat(assets.get(owner, queued.id()).state()).isEqualTo(State.DELETING);
		finishDerived(deleting.cleanup().id());
		assertThat(assets.get(owner, queued.id()).state()).isEqualTo(State.DELETED);
	}

	@Test
	void lateUploadReceiptCannotUndoACommittedCleanupMarker() {
		var fresh = assets.initialize(owner, UUID.randomUUID(), input());
		var receiving = assets.beginUpload(owner, fresh.id(), fresh.version());
		var staged = assets.stageUpload(owner, fresh.id(), receiving.uploadToken(), DIGEST);
		var deleting = assets.delete(owner, fresh.id(), UUID.randomUUID(), new VersionInput(staged.version()));
		jobs.complete(claim(deleting.cleanup()), cleanup(fresh.id()));
		finishDerived(deleting.cleanup().id());
		var late = assets.recordStored(owner, fresh.id(), receiving.uploadToken(), DIGEST);
		assertThat(late.state()).isEqualTo(State.DELETED);
		assertThat(late.canDownload()).isFalse();
		assertCode(() -> assets.complete(owner, fresh.id(), UUID.randomUUID(), new VersionInput(late.version())), "ASSET_DELETING");
		assertCode(() -> assets.beginUpload(owner, fresh.id(), late.version()), "ASSET_DELETING");
		assertThat(count("processing_jobs")).isEqualTo(1);
	}

	@Test
	void executionRetriesAreFiniteAndExplicitRerunsRetainTheOldHistory() {
		var queued = queued();
		JobModels.Lease last = null;
		for (int attempt = 1; attempt <= 3; attempt++) {
			last = claim(jobs.get(owner, queued.verification().id()));
			jobs.fail(last, JobModels.Failure.TRANSIENT_FAILURE);
			due(queued.verification().id());
		}
		var failed = assets.get(owner, queued.id());
		assertThat(failed.state()).isEqualTo(State.FAILED);
		assertThat(failed.canRetry()).isTrue();
		assertThat(failed.verification().steps().getFirst().attempt()).isEqualTo(3);
		assertThat(failed.verification().state()).isEqualTo(JobModels.JobState.FAILED);
		var key = UUID.randomUUID();
		var rerun = assets.retry(owner, queued.id(), key, new VersionInput(failed.version()));
		assertThat(assets.retry(owner, queued.id(), key, new VersionInput(failed.version()))).isEqualTo(rerun);
		assertThat(rerun.verification().id()).isNotEqualTo(failed.verification().id());
		assertThat(rerun.verification().processorVersion()).isEqualTo(failed.verification().processorVersion());
		assertThat(rerun.verification().steps().getFirst().attempt()).isZero();
		assertThat(jobs.get(owner, failed.verification().id()).steps().getFirst().attempt()).isEqualTo(3);
		assertThat(count("asset_runs")).isEqualTo(2);
		assertThat(jobs.complete(last, verification(queued.id()))).isEqualTo(JobModels.FinishStatus.STALE);
	}

	@Test
	void dispatchRecoveryReusesTheExistingEventAndDoesNotCreateAnotherVerificationRun() {
		var queued = queued();
		var event = queued.verification().dispatches().getFirst();
		db.update("UPDATE outbox_events SET state='FAILED',publish_attempts=8,available_at=NULL,last_error='UNKNOWN' WHERE id=?", event.id().toString());
		var failed = assets.get(owner, queued.id());
		assertThat(failed.problem()).isEqualTo(Problem.DISPATCH_FAILED);
		var retried = assets.retry(owner, queued.id(), UUID.randomUUID(), new VersionInput(failed.version()));
		assertThat(retried.verification().id()).isEqualTo(queued.verification().id());
		var recovered = retried.verification().dispatches().getFirst();
		assertThat(recovered.id()).isEqualTo(event.id());
		assertThat(recovered.publishAttempts()).isEqualTo(8);
		assertThat(recovered.publishLimit()).isEqualTo(16);
		assertThat(recovered.state()).isEqualTo(JobModels.PublishState.PENDING);
		assertThat(count("outbox_recoveries")).isEqualTo(1);
		assertThat(count("asset_runs")).isEqualTo(1);
	}

	@Test
	void expiredAbandonedUploadsHaveOneCleanupIntentButAcceptedVerificationIsNotExpired() {
		var fresh = assets.initialize(owner, UUID.randomUUID(), input());
		var receiving = assets.beginUpload(owner, fresh.id(), fresh.version());
		db.update("UPDATE assets SET created_at=UTC_TIMESTAMP(6)-INTERVAL 2 HOUR,upload_expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE id=?", fresh.id().toString());
		assertThat(assets.get(owner, fresh.id()).state()).isEqualTo(State.UPLOAD_EXPIRED);
		assertCode(() -> assets.stageUpload(owner, fresh.id(), receiving.uploadToken(), DIGEST), "UPLOAD_NOT_OPEN");
		assertThat(assets.abandoned(50)).extracting(Row::id).contains(fresh.id());
		assertThat(assets.expire(owner, fresh.id())).isTrue();
		assertThat(assets.expire(owner, fresh.id())).isFalse();
		assertCode(() -> assets.stageUpload(owner, fresh.id(), receiving.uploadToken(), DIGEST), "ASSET_DELETING");
		assertThat(count("processing_jobs")).isEqualTo(1);
		var stored = store(assets.initialize(owner, UUID.randomUUID(), input()));
		db.update("UPDATE assets SET created_at=UTC_TIMESTAMP(6)-INTERVAL 2 HOUR,upload_expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE id=?", stored.id().toString());
		assertThat(assets.get(owner, stored.id()).state()).isEqualTo(State.UPLOAD_EXPIRED);
		assertThat(assets.get(owner, stored.id()).canConfirm()).isFalse();
		assertCode(() -> assets.complete(owner, stored.id(), UUID.randomUUID(), new VersionInput(stored.version())), "UPLOAD_NOT_COMPLETE");
		var queued = queued();
		db.update("UPDATE assets SET created_at=UTC_TIMESTAMP(6)-INTERVAL 2 HOUR,upload_expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE id=?", queued.id().toString());
		assertThat(assets.expire(owner, queued.id())).isFalse();
		assertThat(assets.get(owner, queued.id()).state()).isEqualTo(State.QUEUED);
	}

	@Test
	void invalidatedCleanupIsReportedAsFailedAndExplicitRecoveryDoesNotReactivateItsInput() {
		var fresh = assets.initialize(owner, UUID.randomUUID(), input());
		var deleting = assets.delete(owner, fresh.id(), UUID.randomUUID(), new VersionInput(fresh.version()));
		var oldLease = claim(deleting.cleanup());
		jobs.invalidateInput(owner, deleting.cleanup().inputSnapshotId(), deleting.cleanup().inputRevision());
		var failed = assets.get(owner, fresh.id());
		assertThat(failed.state()).isEqualTo(State.DELETE_FAILED);
		assertThat(failed.problem()).isEqualTo(Problem.INPUT_UNAVAILABLE);
		assertThat(failed.canRetry()).isTrue();
		var key = UUID.randomUUID();
		var recovered = assets.retry(owner, fresh.id(), key, new VersionInput(failed.version()));
		assertThat(assets.retry(owner, fresh.id(), key, new VersionInput(failed.version()))).isEqualTo(recovered);
		assertThat(recovered.cleanup().id()).isNotEqualTo(failed.cleanup().id());
		assertThat(recovered.cleanup().inputSnapshotId()).isNotEqualTo(failed.cleanup().inputSnapshotId());
		assertThat(recovered.cleanup().steps()).allSatisfy(step -> assertThat(step.maxAttempts()).isEqualTo(3));
		assertThat(jobs.get(owner, failed.cleanup().id()).inputAvailable()).isFalse();
		assertThat(jobs.complete(oldLease, cleanup(fresh.id()))).isEqualTo(JobModels.FinishStatus.STALE);
		assertThat(recovered.canDownload()).isFalse();
	}

	@Test
	void aLegacyOriginalOnlyCheckpointIsNotFullDeletionAndConcurrentRecoveryCreatesOneNewRun() throws Exception {
		var fresh = assets.initialize(owner, UUID.randomUUID(), input());
		var legacy = new TransactionTemplate(transactions).execute(status -> {
			var row = mapper.lock(owner, fresh.id());
			var run = UUID.randomUUID();
			var job = jobs.submit(owner, run, new JobModels.Spec("asset.cleanup", "original-v1",
				json.writeValueAsString(new JobInput(row.id(), run, Purpose.CLEANUP, row.sha256(), row.expectedBytes())),
				List.of("asset.cleanup"), 3));
			mapper.run(run, owner, row.id(), Purpose.CLEANUP, 1, job.id(), jobMapper.now());
			assertThat(mapper.cleanup(row, job.id(), jobMapper.now())).isEqualTo(1);
			return job;
		});
		jobs.complete(claim(legacy), cleanup(fresh.id()));
		var pending = assets.get(owner, fresh.id());
		assertThat(pending.state()).isEqualTo(State.DELETING);
		assertThat(pending.deletion()).isEqualTo(new DeletionProgress(true, false, null));
		assertThat(pending.canRetry()).isTrue();
		assertThat(assets.legacyDeletions(25)).contains(new AssetMapper.DeletedAsset(owner, fresh.id()));
		assertThat(concurrent(() -> assets.resumeLegacyDeletion(owner, fresh.id()), () -> assets.resumeLegacyDeletion(owner, fresh.id())))
			.containsExactlyInAnyOrder(true, false);
		var current = assets.get(owner, fresh.id());
		assertThat(current.cleanup().processorVersion()).isEqualTo(AssetService.CLEANUP_VERSION);
		assertThat(current.cleanup().steps()).extracting(JobModels.StepView::name).containsExactly("asset.cleanup", AssetService.PURGE_STEP);
		assertThat(current.cleanup().id()).isNotEqualTo(legacy.id());
		assertThat(count("asset_runs")).isEqualTo(2);
		assertThat(assets.legacyDeletions(25)).doesNotContain(new AssetMapper.DeletedAsset(owner, fresh.id()));
		assertThat(jobs.get(owner, legacy.id()).inputAvailable()).isFalse();
		jobs.complete(claim(current.cleanup()), cleanup(fresh.id()));
		finishDerived(current.cleanup().id());
		assertThat(assets.get(owner, fresh.id()).state()).isEqualTo(State.DELETED);
		assertThat(assets.get(owner, fresh.id()).fileName()).isEqualTo("已删除素材");
		assertThat(jobMapper.input(owner, legacy.inputSnapshotId()).content()).isEqualTo("{\"purged\":true}");
	}

	@Test
	void aCompletedJobCannotClaimDerivedCleanupWithoutTheMatchingTransactionalMarker() {
		for (var invalid : List.of("missing-marker", "wrong-asset", "wrong-time")) {
			var fresh = assets.initialize(owner, UUID.randomUUID(), input());
			var deleting = assets.delete(owner, fresh.id(), UUID.randomUUID(), new VersionInput(fresh.version()));
			jobs.complete(claim(deleting.cleanup()), cleanup(fresh.id()));
			var lease = claim(jobs.get(owner, deleting.cleanup().id()));
			var proof = invalid.equals("missing-marker")
				? new DerivedCleanup(fresh.id(), AssetService.DERIVED_STRATEGY, jobMapper.now())
				: assets.purgeDerived(lease);
			var malformed = switch (invalid) {
				case "wrong-asset" -> new DerivedCleanup(UUID.randomUUID(), proof.strategy(), proof.purgedAt());
				case "wrong-time" -> new DerivedCleanup(fresh.id(), proof.strategy(), proof.purgedAt().plusSeconds(1));
				default -> proof;
			};
			jobs.complete(lease, json.writeValueAsString(malformed));
			assertThatThrownBy(() -> assets.get(owner, fresh.id())).isInstanceOf(IllegalStateException.class)
				.hasMessage("Invalid derived cleanup proof");
		}
	}

	@Test
	void committedPurgingWithoutFinalJobAcceptanceRemainsRecoverableNotFalseSuccess() {
		var fresh = assets.initialize(owner, UUID.randomUUID(), input());
		var deleting = assets.delete(owner, fresh.id(), UUID.randomUUID(), new VersionInput(fresh.version()));
		jobs.complete(claim(deleting.cleanup()), cleanup(fresh.id()));
		var purge = claim(jobs.get(owner, deleting.cleanup().id()));
		var proof = assets.purgeDerived(purge);
		var inProgress = assets.get(owner, fresh.id());
		assertThat(inProgress.deletion().derivedPurged()).isTrue();
		assertThat(inProgress.state()).isEqualTo(State.DELETING);
		var cancelled = jobs.get(owner, deleting.cleanup().id());
		jobs.cancel(owner, cancelled.id(), cancelled.version());
		assertThat(jobs.complete(purge, json.writeValueAsString(proof))).isEqualTo(JobModels.FinishStatus.STALE);
		var failed = assets.get(owner, fresh.id());
		assertThat(failed.state()).isEqualTo(State.DELETE_FAILED);
		assertThat(failed.canRetry()).isTrue();
		var retry = assets.retry(owner, fresh.id(), UUID.randomUUID(), new VersionInput(failed.version()));
		jobs.complete(claim(retry.cleanup()), cleanup(fresh.id()));
		finishDerived(retry.cleanup().id());
		var complete = assets.get(owner, fresh.id());
		assertThat(complete.state()).isEqualTo(State.DELETED);
		assertThat(complete.deletion().derivedPurgedAt()).isEqualTo(proof.purgedAt());
		assertThat(jobs.get(owner, cancelled.id()).state()).isEqualTo(JobModels.JobState.CANCELLED);
	}

	private Initialize input() { return new Initialize(application, interview, "synthetic.pdf", "application/pdf", Kind.PDF, 100); }
	private View store(View fresh) {
		var row = assets.beginUpload(owner, fresh.id(), fresh.version());
		assets.stageUpload(owner, fresh.id(), row.uploadToken(), DIGEST);
		return assets.recordStored(owner, fresh.id(), row.uploadToken(), DIGEST);
	}
	private View queued() {
		var stored = store(assets.initialize(owner, UUID.randomUUID(), input()));
		return assets.complete(owner, stored.id(), UUID.randomUUID(), new VersionInput(stored.version()));
	}
	private JobModels.Lease claim(JobModels.JobView job) {
		var step = job.steps().stream().filter(item -> item.state() == JobModels.StepState.QUEUED
			|| item.state() == JobModels.StepState.RETRY_WAIT).findFirst().orElseThrow();
		var event = jobMapper.envelope(job.dispatches().stream().filter(item -> item.stepId().equals(step.id())
			&& item.attempt() == step.attempt() + 1).findFirst().orElseThrow().id());
		var claim = jobs.claim(event, UUID.randomUUID());
		assertThat(claim.status()).isEqualTo(JobModels.ClaimStatus.ACQUIRED);
		return claim.lease();
	}
	private void finishDerived(UUID job) {
		var lease = claim(jobs.get(owner, job));
		assertThat(lease.stepName()).isEqualTo(AssetService.PURGE_STEP);
		assertThat(jobs.complete(lease, json.writeValueAsString(assets.purgeDerived(lease)))).isEqualTo(JobModels.FinishStatus.COMMITTED);
	}
	private String verification(UUID asset) {
		return json.writeValueAsString(new Verification(asset, HASH, true, null, new Media(Format.PDF, HASH, 100, null, null, null, 1)));
	}
	private String cleanup(UUID asset) {
		return json.writeValueAsString(new Cleanup(asset, UploadPolicy.CLEANUP_STRATEGY, 0L, true));
	}
	private void due(UUID job) {
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", job.toString());
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", job.toString());
	}
	private long count(String table) { return db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=?", Long.class, owner.toString()); }
	private UUID user() {
		var id = UUID.randomUUID();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic asset fixture','UTC',UTC_TIMESTAMP(6))",
			id.toString(), "asset-it-" + id.toString().replace("-", ""), "!not-an-authenticating-hash");
		owners.add(id);
		return id;
	}
	private UUID application(UUID user) {
		var id = UUID.randomUUID();
		db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Synthetic','Fixture','INTERVIEWING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
			id.toString(), user.toString());
		return id;
	}
	private UUID interview(UUID user, UUID applicationId) {
		var id = UUID.randomUUID();
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Synthetic round','COMPLETED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
			id.toString(), user.toString(), applicationId.toString());
		return id;
	}
	private static void assertCode(Runnable action, String code) {
		assertThatThrownBy(action::run).isInstanceOf(AppException.class).extracting(error -> ((AppException) error).code()).isEqualTo(code);
	}
	private static <T> List<T> concurrent(Callable<T> first, Callable<T> second) throws Exception {
		var start = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var a = pool.submit(() -> { start.await(); return first.call(); });
			var b = pool.submit(() -> { start.await(); return second.call(); });
			start.countDown();
			return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
		}
	}
}
