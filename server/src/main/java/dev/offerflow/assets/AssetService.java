package dev.offerflow.assets;

import java.util.Objects;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.agents.AgentCleanup;
import dev.offerflow.common.AppException;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.common.ListQuery;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.common.PageCursor;
import dev.offerflow.common.RequestHash;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.jobs.JobModels;
import dev.offerflow.jobs.JobService;
import dev.offerflow.jobs.JobWorker;
import dev.offerflow.recovery.RecoveryJournal;
import dev.offerflow.assets.AssetModels.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class AssetService {
	public static final String CLEANUP_VERSION = "deletion-v1";
	public static final String PURGE_STEP = "asset.purge";
	public static final String DERIVED_STRATEGY = "private-content-v1";
	private final AssetMapper mapper;
	private final JobMapper jobMapper;
	private final JobService jobs;
	private final AgentCleanup agentCleanup;
	private final IdempotencyMapper idempotency;
	private final JsonMapper json;
	private final RecoveryJournal journal;

	public AssetService(AssetMapper mapper, JobMapper jobMapper, JobService jobs, AgentCleanup agentCleanup,
			IdempotencyMapper idempotency, JsonMapper json, RecoveryJournal journal) {
		this.mapper = mapper; this.jobMapper = jobMapper; this.jobs = jobs; this.agentCleanup = agentCleanup;
		this.idempotency = idempotency; this.json = json;
		this.journal = journal;
	}

	public View initialize(@NotNull UUID owner, @NotNull UUID key, @NotNull @Valid Initialize input) {
		UploadPolicy.initialize(input);
		var candidate = UUID.randomUUID();
		var previous = reserve(owner, "INITIALIZE_ASSET", key, input, candidate);
		if (!previous.equals(candidate)) return get(owner, previous);
		checkInterview(owner, input.applicationId(), input.interviewId());
		var now = jobMapper.now();
		mapper.insert(owner, candidate, input, OriginalStore.objectKey(owner, candidate), now, now.plus(UploadPolicy.UPLOAD_WINDOW));
		return get(owner, candidate);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public View get(@NotNull UUID owner, @NotNull UUID id) { return view(owned(owner, id)); }

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Page<View> list(@NotNull UUID owner, @NotNull UUID application, @NotNull UUID interview,
			String cursor, @Min(1) @Max(50) int limit) {
		checkInterview(owner, application, interview);
		var page = ListQuery.page(mapper.list(owner, application, interview, PageCursor.decode(cursor), limit + 1),
			limit, row -> new PageCursor(row.createdAt(), row.id()));
		return new Page<>(page.items().stream().map(this::view).toList(), page.nextCursor());
	}

	public Row beginUpload(@NotNull UUID owner, @NotNull UUID id, @Min(0) long version) {
		var row = locked(owner, id);
		version(row, version);
		active(row);
		if (row.uploadState() != UploadState.WAITING || !row.uploadExpiresAt().isAfter(jobMapper.now())) {
			throw conflict("UPLOAD_NOT_OPEN", "这次上传已经开始或已过期；请读取当前状态，不要重复发送文件。");
		}
		changed(mapper.begin(row, UUID.randomUUID(), jobMapper.now()));
		return owned(owner, id);
	}

	// Only the server upload path may provide this digest, after it has consumed and bounded the whole body.
	public Row stageUpload(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID token, @NotNull @Valid Digest digest) {
		var row = locked(owner, id);
		token(row, token);
		active(row);
		if (!row.uploadExpiresAt().isAfter(jobMapper.now())) throw conflict("UPLOAD_NOT_OPEN", "这次上传已过期，不能再发送原件。");
		if (row.uploadState() != UploadState.RECEIVING) throw conflict("UPLOAD_NOT_RECEIVING", "上传状态已改变。");
		if (digest.bytes() != row.expectedBytes()) throw conflict("UPLOAD_LENGTH_MISMATCH", "收到的文件长度与上传声明不一致。");
		changed(mapper.stage(row, digest, jobMapper.now()));
		return owned(owner, id);
	}

	// A late storage response records transport facts but never removes the deletion tombstone.
	public View recordStored(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID token, @NotNull @Valid Digest digest) {
		var row = locked(owner, id);
		token(row, token);
		if (!Objects.equals(row.sha256(), digest.sha256()) || !Objects.equals(row.receivedBytes(), digest.bytes())) {
			throw conflict("UPLOAD_RECEIPT_MISMATCH", "存储回执与本次上传内容不一致。");
		}
		if (row.uploadState() == UploadState.STORED) return view(row);
		if (row.uploadState() != UploadState.STORING
				&& !(row.uploadState() == UploadState.FAILED && row.uploadFailure() == UploadFailure.REMOTE_UNKNOWN)) {
			throw conflict("UPLOAD_NOT_STORING", "不能为未发送的文件确认存储结果。");
		}
		changed(mapper.receipt(row, UploadState.STORED, null, jobMapper.now()));
		return get(owner, id);
	}

	public View recordUploadFailure(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID token, @NotNull UploadFailure failure) {
		var row = locked(owner, id);
		token(row, token);
		if (row.uploadState() == UploadState.STORED) return view(row);
		if (row.uploadState() == UploadState.FAILED) {
			if (row.uploadFailure() != failure) throw conflict("UPLOAD_RECEIPT_MISMATCH", "已有上传失败记录不会被覆盖。");
			return view(row);
		}
		var remote = failure == UploadFailure.REMOTE_UNKNOWN || failure == UploadFailure.REMOTE_REJECTED;
		if ((remote && row.uploadState() != UploadState.STORING) || (!remote && row.uploadState() != UploadState.RECEIVING)) {
			throw conflict("UPLOAD_RECEIPT_MISMATCH", "失败回执与上传阶段不一致。");
		}
		changed(mapper.receipt(row, UploadState.FAILED, failure, jobMapper.now()));
		return get(owner, id);
	}

	private record Command(UUID assetId, VersionInput input) {}
	private record ReplayCommand(UUID operation, UUID asset) {}

	public View complete(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid VersionInput input) {
		var nonce = UUID.randomUUID();
		var prior = reserve(owner, "COMPLETE_ASSET_UPLOAD", key, new Command(id, input), nonce);
		if (!prior.equals(nonce)) return get(owner, prior);
		var row = locked(owner, id);
		version(row, input.version());
		active(row);
		if (row.uploadState() != UploadState.STORED || row.verificationJobId() != null
				|| !row.uploadExpiresAt().isAfter(jobMapper.now())) {
			throw conflict("UPLOAD_NOT_COMPLETE", "原件尚未确认入库、上传已过期或已开始核验，请先读取当前状态。");
		}
		var job = newRun(row, Purpose.VERIFY);
		changed(mapper.verification(row, job, jobMapper.now()));
		bind(owner, "COMPLETE_ASSET_UPLOAD", key, nonce, id);
		return get(owner, id);
	}

	public View delete(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid VersionInput input) {
		var nonce = UUID.randomUUID();
		var prior = reserve(owner, "DELETE_ASSET", key, new Command(id, input), nonce);
		if (!prior.equals(nonce)) return get(owner, prior);
		var row = locked(owner, id);
		agentCleanup.lockPlansForAsset(owner);
		version(row, input.version());
		if (row.deleteRequestedAt() == null) deleteLocked(row);
		bind(owner, "DELETE_ASSET", key, nonce, id);
		return get(owner, id);
	}

	public View retry(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid VersionInput input) {
		var nonce = UUID.randomUUID();
		var prior = reserve(owner, "RETRY_ASSET", key, new Command(id, input), nonce);
		if (!prior.equals(nonce)) return get(owner, prior);
		var row = locked(owner, id);
		if (row.deleteRequestedAt() != null) agentCleanup.lockPlansForAsset(owner);
		version(row, input.version());
		var current = view(row);
		if (!current.canRetry()) throw conflict("ASSET_NOT_RETRYABLE", "当前状态不能重试；内容核验不通过时需上传修正后的新文件。");
		var purpose = row.deleteRequestedAt() == null ? Purpose.VERIFY : Purpose.CLEANUP;
		var job = purpose == Purpose.VERIFY ? current.verification() : current.cleanup();
		var failedDispatch = dispatch(job);
		if (failedDispatch != null) {
			jobs.retryDispatch(owner, job.id(), failedDispatch.id(), job.version());
			changed(mapper.touch(row, jobMapper.now()));
		} else {
			var next = newRun(row, purpose);
			changed(purpose == Purpose.VERIFY ? mapper.verification(row, next, jobMapper.now()) : mapper.cleanup(row, next, jobMapper.now()));
			if (purpose == Purpose.CLEANUP) invalidateDerived(owned(owner, id));
		}
		bind(owner, "RETRY_ASSET", key, nonce, id);
		return get(owner, id);
	}

	@Transactional(readOnly = true)
	public java.util.List<Row> abandoned(@Min(1) @Max(50) int limit) { return mapper.abandoned(limit); }

	@Transactional(readOnly = true)
	public java.util.List<AssetMapper.DeletedAsset> legacyDeletions(@Min(1) @Max(50) int limit) { return mapper.legacyDeletions(limit); }

	public boolean resumeLegacyDeletion(@NotNull UUID owner, @NotNull UUID id) {
		var row = locked(owner, id);
		agentCleanup.lockPlansForAsset(owner);
		if (row.deleteRequestedAt() == null || row.derivedPurgedAt() != null) return false;
		var job = jobs.lockForProjection(owner, row.cleanupJobId());
		if (!job.inputAvailable() || !job.processorVersion().equals("original-v1")
				|| job.state() != JobModels.JobState.COMPLETED) return false;
		originalErased(row, job);
		changed(mapper.cleanup(row, newRun(row, Purpose.CLEANUP), jobMapper.now()));
		invalidateDerived(owned(owner, id));
		return true;
	}

	public boolean expire(@NotNull UUID owner, @NotNull UUID id) {
		var row = locked(owner, id);
		agentCleanup.lockPlansForAsset(owner);
		if (row.deleteRequestedAt() != null || row.verificationJobId() != null || row.uploadExpiresAt().isAfter(jobMapper.now())) return false;
		deleteLocked(row);
		return true;
	}

	public java.util.Optional<View> replayDeletion(@NotNull UUID operation, @NotNull UUID owner, @NotNull UUID id) {
		var deletion = journal.authorizeReplay(operation, owner, id);
		var existingOwner = mapper.owner(id);
		if (existingOwner == null) return java.util.Optional.empty();
		if (!owner.equals(existingOwner)) throw new RecoveryJournal.Blocked();
		var key = UUID.nameUUIDFromBytes((operation + ":" + id).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
		var nonce = UUID.randomUUID();
		var prior = reserve(owner, "RESTORE_ASSET_DELETE", key, new ReplayCommand(operation, id), nonce);
		if (!prior.equals(nonce)) return java.util.Optional.of(get(owner, prior));
		var row = locked(owner, id);
		agentCleanup.lockPlansForAsset(owner);
		if (row.deleteRequestedAt() != null && !row.deleteRequestedAt().equals(deletion.requestedAt())) throw new RecoveryJournal.Blocked();
		changed(mapper.cleanupAt(row, newRun(row, Purpose.CLEANUP), deletion.requestedAt(), jobMapper.now()));
		invalidateDerived(owned(owner, id));
		bind(owner, "RESTORE_ASSET_DELETE", key, nonce, id);
		return java.util.Optional.of(get(owner, id));
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, noRollbackFor = AppException.class)
	public Row readableOriginal(@NotNull UUID owner, @NotNull UUID id) {
		var row = owned(owner, id);
		if (!view(row).canDownload()) throw conflict("ORIGINAL_NOT_AVAILABLE", "原件尚未通过核验或已进入删除流程。");
		return row;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Row recoverableUpload(@NotNull UUID owner, @NotNull UUID id, @Min(0) long expectedVersion) {
		var row = owned(owner, id);
		version(row, expectedVersion);
		active(row);
		if (!row.uploadExpiresAt().isAfter(jobMapper.now()) || row.sha256() == null
				|| (row.uploadState() != UploadState.STORING && !(row.uploadState() == UploadState.FAILED
					&& row.uploadFailure() == UploadFailure.REMOTE_UNKNOWN))) {
			throw conflict("UPLOAD_NOT_RECOVERABLE", "当前上传状态不能核对存储回执，请读取最新状态。");
		}
		return row;
	}

	public Source sourceForLease(@NotNull JobModels.Lease lease, @NotNull Purpose purpose) {
		if (!jobs.renew(lease)) throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		var job = jobMapper.workerJob(lease.event().jobId());
		var run = mapper.runByJob(job.ownerId(), job.id());
		if (run == null || run.purpose() != purpose) throw new IllegalStateException("Missing durable asset/job association");
		var row = owned(job.ownerId(), run.assetId());
		var snapshot = jobMapper.input(job.ownerId(), job.inputSnapshotId());
		var input = json.readValue(snapshot.content(), JobInput.class);
		var metadataMatches = purpose == Purpose.CLEANUP && CLEANUP_VERSION.equals(job.processorVersion())
			? input.bytes() == 0 && input.sha256() == null
			: input.bytes() == row.expectedBytes() && Objects.equals(input.sha256(), row.sha256());
		if (!row.id().equals(input.assetId()) || !run.id().equals(input.runId()) || input.purpose() != purpose || !metadataMatches) {
			throw new IllegalStateException("Asset input binding changed");
		}
		var current = purpose == Purpose.VERIFY ? row.verificationJobId() : row.cleanupJobId();
		if (!job.id().equals(current) || (purpose == Purpose.VERIFY && row.deleteRequestedAt() != null)) {
			throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		}
		return new Source(row, run);
	}

	public DerivedCleanup purgeDerived(@NotNull JobModels.Lease lease) {
		var job = jobMapper.workerJob(lease.event().jobId());
		var run = job == null ? null : mapper.runByJob(job.ownerId(), job.id());
		if (run == null || !PURGE_STEP.equals(lease.stepName()) || !CLEANUP_VERSION.equals(job.processorVersion())) {
			throw new IllegalStateException("Invalid derived cleanup association");
		}
		var row = locked(job.ownerId(), run.assetId());
		agentCleanup.lockPlansForAsset(row.ownerId());
		sourceForLease(lease, Purpose.CLEANUP);
		if (row.deleteRequestedAt() == null || !originalErased(row, jobs.get(row.ownerId(), job.id()))) {
			throw new IllegalStateException("Derived cleanup requires a committed original barrier");
		}
		invalidateDerived(row);
		agentCleanup.purgeForAsset(row.ownerId(), row.id());
		for (var reference : agentCleanup.references(row.ownerId(), row.id())) {
			changed(mapper.purgeInput(row.ownerId(), reference.jobId()));
		}
		for (var id : mapper.derivedJobs(row.ownerId(), row.id(), row.cleanupJobId())) {
			if (jobs.get(row.ownerId(), id).inputAvailable()) throw new IllegalStateException("Cannot purge a live job input");
			changed(mapper.purgeInput(row.ownerId(), id));
			mapper.purgeResults(row.ownerId(), id);
		}
		mapper.purgeParsing(row.ownerId(), row.id());
		mapper.purgeEvidenceBodies(row.ownerId(), row.id());
		mapper.purgeEvidenceFragments(row.ownerId(), row.id());
		mapper.purgeEvidenceRevisions(row.ownerId(), row.id());
		mapper.purgeEvidenceDocument(row.ownerId(), row.id());
		if (!jobs.renew(lease)) throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		if (row.derivedPurgedAt() == null) changed(mapper.purged(row, jobMapper.now()));
		return new DerivedCleanup(row.id(), DERIVED_STRATEGY, owned(row.ownerId(), row.id()).derivedPurgedAt());
	}

	private void deleteLocked(Row row) {
		changed(mapper.cleanup(row, newRun(row, Purpose.CLEANUP), jobMapper.now()));
		invalidateDerived(owned(row.ownerId(), row.id()));
		journal.record(owned(row.ownerId(), row.id()));
	}

	private void invalidateDerived(Row row) {
		if (row.deleteRequestedAt() == null) throw new IllegalStateException("Derived invalidation requires a tombstone");
		agentCleanup.invalidateForAsset(row.ownerId(), row.id());
		for (var id : mapper.derivedJobs(row.ownerId(), row.id(), row.cleanupJobId())) {
			var job = jobs.get(row.ownerId(), id);
			if (job.inputAvailable()) jobs.invalidateInput(row.ownerId(), job.inputSnapshotId(), job.inputRevision());
		}
	}

	private UUID newRun(Row row, Purpose purpose) {
		var run = UUID.randomUUID();
		var name = purpose == Purpose.VERIFY ? "asset.verify" : "asset.cleanup";
		var cleanup = purpose == Purpose.CLEANUP;
		var content = json.writeValueAsString(new JobInput(row.id(), run, purpose, cleanup ? null : row.sha256(), cleanup ? 0 : row.expectedBytes()));
		var job = jobs.submit(row.ownerId(), run, new JobModels.Spec(name, cleanup ? CLEANUP_VERSION : "original-v1", content,
			cleanup ? java.util.List.of(name, PURGE_STEP) : java.util.List.of(name), 3));
		mapper.run(run, row.ownerId(), row.id(), purpose, Math.addExact(mapper.runNumber(row.ownerId(), row.id(), purpose), 1), job.id(), jobMapper.now());
		return job.id();
	}

	private View view(Row row) {
		var verification = row.verificationJobId() == null ? null : jobs.get(row.ownerId(), row.verificationJobId());
		var cleanup = row.cleanupJobId() == null ? null : jobs.get(row.ownerId(), row.cleanupJobId());
		State state;
		Problem problem = null;
		Media media = null;
		DeletionProgress deletion = null;
		boolean retry = false;
		if (row.deleteRequestedAt() != null) {
			if (cleanup == null) throw new IllegalStateException("Deletion has no cleanup job");
			var erased = originalErased(row, cleanup);
			deletion = new DeletionProgress(erased, row.derivedPurgedAt() != null, row.derivedPurgedAt());
			if (!cleanup.inputAvailable()) {
				state = State.DELETE_FAILED; problem = Problem.INPUT_UNAVAILABLE; retry = true;
			} else if (cleanup.state() == JobModels.JobState.COMPLETED && CLEANUP_VERSION.equals(cleanup.processorVersion())) {
				var proof = json.readValue(result(row, cleanup, Purpose.CLEANUP, 1), DerivedCleanup.class);
				if (!erased || !row.id().equals(proof.assetId()) || !DERIVED_STRATEGY.equals(proof.strategy())
						|| row.derivedPurgedAt() == null || !row.derivedPurgedAt().equals(proof.purgedAt())) {
					throw new IllegalStateException("Invalid derived cleanup proof");
				}
				state = State.DELETED;
			} else {
				var legacy = cleanup.state() == JobModels.JobState.COMPLETED;
				retry = legacy || retryable(cleanup);
				state = retry && !legacy ? State.DELETE_FAILED : State.DELETING;
				if (retry && !legacy) problem = dispatch(cleanup) != null ? Problem.DISPATCH_FAILED : Problem.EXECUTION_FAILED;
			}
		} else if (verification != null) {
			if (!verification.inputAvailable()) { state = State.FAILED; problem = Problem.INPUT_UNAVAILABLE; }
			else if (verification.state() == JobModels.JobState.COMPLETED) {
				var proof = json.readValue(result(row, verification, Purpose.VERIFY, 0), Verification.class);
				if (!row.id().equals(proof.assetId()) || !Objects.equals(row.sha256(), proof.sha256())) {
					throw new IllegalStateException("Verification is bound to another original");
				}
				if (proof.valid()) {
					if (proof.problem() != null || UploadPolicy.media(row.kind(), row.fileName(),
							new Digest(row.sha256(), row.expectedBytes()), proof.media()) != null) {
						throw new IllegalStateException("Invalid successful verification result");
					}
					state = State.READY; media = proof.media();
				} else {
					if (proof.problem() == null || proof.media() != null || !java.util.Set.of(Problem.TYPE_MISMATCH,
							Problem.CORRUPT_MEDIA, Problem.LIMIT_EXCEEDED, Problem.ENCRYPTED_PDF, Problem.FILE_CHANGED).contains(proof.problem())) {
						throw new IllegalStateException("Invalid rejected verification result");
					}
					state = State.REJECTED; problem = proof.problem();
				}
			} else if (dispatch(verification) != null) {
				state = State.FAILED; problem = Problem.DISPATCH_FAILED; retry = true;
			} else {
				state = switch (verification.state()) {
					case QUEUED -> State.QUEUED; case RUNNING -> State.VERIFYING; case RETRY_WAIT -> State.RETRY_WAIT;
					default -> State.FAILED;
				};
				if (state == State.FAILED) { problem = Problem.EXECUTION_FAILED; retry = retryable(verification); }
			}
		} else {
			state = !row.uploadExpiresAt().isAfter(jobMapper.now()) ? State.UPLOAD_EXPIRED : switch (row.uploadState()) {
				case WAITING -> State.WAITING_UPLOAD; case RECEIVING, STORING -> State.UPLOADING;
				case STORED -> State.WAITING_CONFIRMATION; case FAILED -> State.UPLOAD_FAILED;
			};
		}
		return new View(row.id(), row.applicationId(), row.interviewId(), row.fileName(), row.declaredContentType(), row.kind(),
			row.expectedBytes(), state, row.version(), row.createdAt(), row.updatedAt(), row.uploadExpiresAt(), row.deleteRequestedAt(),
			row.uploadFailure(), problem, media, verification, cleanup, state == State.WAITING_CONFIRMATION, retry, state == State.READY,
			row.deleteRequestedAt() == null && row.uploadExpiresAt().isAfter(jobMapper.now()) && row.sha256() != null
				&& (row.uploadState() == UploadState.STORING || (row.uploadState() == UploadState.FAILED && row.uploadFailure() == UploadFailure.REMOTE_UNKNOWN)),
			deletion);
	}

	private void definition(JobModels.JobView job, Purpose purpose) {
		var name = purpose == Purpose.VERIFY ? "asset.verify" : "asset.cleanup";
		var derived = purpose == Purpose.CLEANUP && CLEANUP_VERSION.equals(job.processorVersion());
		if (!name.equals(job.operation()) || (!derived && !"original-v1".equals(job.processorVersion()))
				|| job.steps().size() != (derived ? 2 : 1) || !name.equals(job.steps().getFirst().name())
				|| (derived && !PURGE_STEP.equals(job.steps().get(1).name()))) {
			throw new IllegalStateException("Invalid asset job definition");
		}
	}

	private boolean originalErased(Row row, JobModels.JobView job) {
		definition(job, Purpose.CLEANUP);
		if (job.steps().getFirst().state() != JobModels.StepState.COMPLETED) return false;
		var proof = json.readValue(result(row, job, Purpose.CLEANUP, 0), Cleanup.class);
		if (!row.id().equals(proof.assetId()) || !UploadPolicy.CLEANUP_STRATEGY.equals(proof.strategy())
				|| proof.retainedBytes() == null || proof.retainedBytes() != 0 || !proof.markerPresent()) {
			throw new IllegalStateException("Invalid original cleanup proof");
		}
		return true;
	}

	private String result(Row row, JobModels.JobView job, Purpose purpose, int order) {
		definition(job, purpose);
		if (job.steps().get(order).state() != JobModels.StepState.COMPLETED) throw new IllegalStateException("Asset stage is not committed");
		var run = mapper.runByJob(row.ownerId(), job.id());
		if (run == null || !row.id().equals(run.assetId()) || run.purpose() != purpose) {
			throw new IllegalStateException("Asset result has no matching durable run");
		}
		var result = mapper.result(row.ownerId(), job.id(), order);
		if (result == null) throw new IllegalStateException("Missing committed asset checkpoint");
		return result;
	}

	private static boolean retryable(JobModels.JobView job) {
		return job.inputAvailable() && (dispatch(job) != null || job.state() == JobModels.JobState.FAILED || job.state() == JobModels.JobState.CANCELLED);
	}

	private static JobModels.DispatchView dispatch(JobModels.JobView job) {
		return job.failedDispatch();
	}

	private UUID reserve(UUID owner, String operation, UUID key, Object input, UUID candidate) {
		var hash = RequestHash.of(json, input);
		idempotency.reserve(owner, operation, key, hash, candidate, jobMapper.now());
		var previous = idempotency.replay(owner, operation, key);
		if (!hash.equals(previous.requestHash())) throw conflict("IDEMPOTENCY_CONFLICT", "同一提交编号不能用于不同内容。");
		return previous.resultId();
	}
	private void bind(UUID owner, String operation, UUID key, UUID candidate, UUID asset) {
		changed(idempotency.bindReservedResult(owner, operation, key, candidate, asset));
	}
	private void checkInterview(UUID owner, UUID application, UUID interview) {
		if (mapper.interview(owner, application, interview) != 1) throw AppException.notFound();
	}
	private Row owned(UUID owner, UUID id) {
		var row = mapper.row(owner, id); if (row == null) throw AppException.notFound(); return row;
	}
	private Row locked(UUID owner, UUID id) {
		var row = mapper.lock(owner, id); if (row == null) throw AppException.notFound(); return row;
	}
	private static void token(Row row, UUID token) {
		if (!token.equals(row.uploadToken())) throw conflict("UPLOAD_TOKEN_MISMATCH", "上传回执不属于当前尝试。");
	}
	private static void version(Row row, long expected) { if (row.version() != expected) throw AppException.conflict(); }
	private static void active(Row row) {
		if (row.deleteRequestedAt() != null) throw conflict("ASSET_DELETING", "素材已进入删除流程，不能继续上传或处理。");
	}
	private static void changed(int count) { if (count != 1) throw AppException.conflict(); }
	private static AppException conflict(String code, String message) { return new AppException(HttpStatus.CONFLICT, code, message); }
}
