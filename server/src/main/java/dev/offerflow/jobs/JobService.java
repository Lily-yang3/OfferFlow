package dev.offerflow.jobs;

import java.time.Instant;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.common.RequestHash;
import dev.offerflow.jobs.JobModels.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class JobService {
	private static final String CREATE = "CREATE_PROCESSING_JOB";
	private final JobMapper mapper;
	private final IdempotencyMapper idempotency;
	private final JsonMapper json;
	private ObjectProvider<JobPublicationGuard> publicationGuards;
	private ObjectProvider<JobChangeListener> changeListeners;

	public JobService(JobMapper mapper, IdempotencyMapper idempotency, JsonMapper json) {
		this.mapper = mapper; this.idempotency = idempotency; this.json = json;
	}

	@Autowired
	void publicationGuards(ObjectProvider<JobPublicationGuard> guards) { this.publicationGuards = guards; }
	@Autowired
	void changeListeners(ObjectProvider<JobChangeListener> listeners) { this.changeListeners = listeners; }

	public JobView submit(@NotNull UUID owner, @NotNull UUID key, @NotNull @Valid Spec spec) {
		JobRules.validate(spec, json);
		var id = UUID.randomUUID();
		var hash = RequestHash.of(json, spec);
		var now = mapper.now();
		idempotency.reserve(owner, CREATE, key, hash, id, now);
		var previous = idempotency.replay(owner, CREATE, key);
		if (!previous.requestHash().equals(hash)) {
			throw conflict("IDEMPOTENCY_CONFLICT", "同一提交编号不能用于不同内容。");
		}
		if (!previous.resultId().equals(id)) return get(owner, previous.resultId());

		var inputHash = RequestHash.of(json, spec.input());
		mapper.reserveInput(owner, UUID.randomUUID(), inputHash, spec.input(), now);
		var input = mapper.inputByHash(owner, inputHash);
		if (!input.available()) throw conflict("JOB_INPUT_UNAVAILABLE", "任务输入已失效，不能继续处理。");
		var equivalent = mapper.equivalent(owner, spec.operation(), input.id(), spec.processorVersion());
		if (equivalent != null) {
			if (!equivalent.definitionHash().equals(hash)) {
				throw conflict("JOB_DEFINITION_CONFLICT", "相同处理版本的阶段配置不能改变。");
			}
			changed(idempotency.bindReservedResult(owner, CREATE, key, id, equivalent.id()));
			return get(owner, equivalent.id());
		}
		mapper.insertJob(owner, id, spec, input, hash, requestId(), now);
		for (var order = 0; order < spec.steps().size(); order++) {
			var step = UUID.randomUUID();
			mapper.insertStep(owner, id, step, order, spec.steps().get(order),
				order == 0 ? StepState.QUEUED : StepState.BLOCKED, spec.maxAttempts(), order == 0 ? now : null, now);
			if (order == 0) enqueue(owner, id, step, 1, now, now);
		}
		return get(owner, id);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, noRollbackFor = AppException.class)
	public JobView get(UUID owner, UUID id) {
		var job = mapper.job(owner, id);
		if (job == null) throw AppException.notFound();
		var input = mapper.input(owner, job.inputSnapshotId());
		return new JobView(job.id(), job.operation(), job.processorVersion(), job.state(), job.version(),
			job.inputSnapshotId(), job.inputRevision(), input.available() && input.revision() == job.inputRevision(),
			job.createdAt(), job.updatedAt(),
			mapper.steps(owner, id).stream().map(step -> new StepView(step.id(), step.name(), step.state(), step.attempt(),
				step.maxAttempts(), step.resultId(), step.lastError(), step.nextAttemptAt())).toList(),
			mapper.outbox(owner, id).stream().map(event -> new DispatchView(event.id(), event.stepId(), event.attempt(),
				event.state(), event.publishAttempts(), event.publishLimit(), event.lastError(), event.availableAt())).toList());
	}

	// Serialize input invalidation and job completion with the caller's projection commit.
	@Transactional(propagation = Propagation.MANDATORY)
	public JobView lockForProjection(@NotNull UUID owner, @NotNull UUID id) {
		lock(id, owner);
		return get(owner, id);
	}

	public JobView retryDispatch(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID eventId, @Min(0) long version) {
		var locked = lock(id, owner);
		var job = locked.job();
		if (job.version() != version) throw AppException.conflict();
		var event = mapper.envelope(eventId);
		if (event == null || !event.jobId().equals(id)) throw AppException.notFound();
		var step = step(job, event.stepId());
		var row = mapper.outboxForUpdate(eventId);
		var waiting = (job.state() == JobState.QUEUED && step.state() == StepState.QUEUED)
			|| (job.state() == JobState.RETRY_WAIT && step.state() == StepState.RETRY_WAIT);
		if (!waiting || !locked.input().available() || locked.input().revision() != job.inputRevision()
				|| row.state() != PublishState.FAILED || row.publishAttempts() != row.publishLimit()
				|| step.attempt() + 1 != row.attempt() || step.attempt() >= step.maxAttempts()) {
			throw conflict("JOB_DISPATCH_NOT_RETRYABLE", "只有仍在等待执行且派发次数已用尽的当前任务消息可以重试。");
		}

		if (row.publishLimit() > Integer.MAX_VALUE - JobRules.MAX_PUBLICATIONS) {
			throw conflict("JOB_PUBLICATION_LIMIT", "任务的累计派发额度已达到上限。");
		}
		var limit = row.publishLimit() + JobRules.MAX_PUBLICATIONS;
		var now = mapper.now();
		var due = step.nextAttemptAt().isAfter(now) ? step.nextAttemptAt() : now;
		mapper.recordRecovery(row, limit, job.version(), requestId(), now);
		changed(mapper.retryPublication(row, limit, due, now));
		state(job, job.state(), now);
		return get(owner, id);
	}

	public JobView cancel(@NotNull UUID owner, @NotNull UUID id, @Min(0) long version) {
		var locked = lock(id, owner);
		var job = locked.job();
		if (job.version() != version) throw AppException.conflict();
		if (job.state() == JobState.CANCELLED) return get(owner, id);
		if (JobRules.terminal(job.state())) throw conflict("JOB_TERMINAL", "任务已结束，不能再取消。");
		stop(job, JobState.CANCELLED, StepState.CANCELLED, mapper.now());
		return get(owner, id);
	}

	public void invalidateInput(@NotNull UUID owner, @NotNull UUID id, @Min(1) long revision) {
		var input = mapper.inputForUpdate(owner, id);
		if (input == null) throw AppException.notFound();
		if (input.revision() != revision) throw AppException.conflict();
		if (!input.available()) return;
		changed(mapper.invalidateInput(owner, id, revision));
		for (var jobId : mapper.jobsForInput(owner, id)) {
			var job = mapper.jobForUpdate(owner, jobId);
			if (!JobRules.terminal(job.state())) stop(job, JobState.EXPIRED, StepState.EXPIRED, mapper.now());
		}
	}

	public Claim claim(@NotNull Envelope event, @NotNull UUID worker) {
		checkEvent(event);
		var locked = lock(event.jobId(), null);
		var job = locked.job();
		var step = step(job, event.stepId());
		var now = mapper.now();
		if (step.state() == StepState.COMPLETED) return new Claim(ClaimStatus.DUPLICATE, null);
		if (JobRules.terminal(job.state())) return new Claim(ClaimStatus.STALE, null);
		if (!locked.input().available() || locked.input().revision() != job.inputRevision()) {
			stop(job, JobState.EXPIRED, StepState.EXPIRED, now);
			return new Claim(ClaimStatus.STALE, null);
		}
		if (step.state() == StepState.RUNNING) {
			if (step.leaseUntil().isAfter(now)) return new Claim(ClaimStatus.BUSY, null);
			failLocked(job, step, Failure.LEASE_EXPIRED, now);
			return new Claim(ClaimStatus.STALE, null);
		}
		if (step.attempt() + 1 != event.attempt() || step.attempt() >= step.maxAttempts()) return new Claim(ClaimStatus.STALE, null);
		if ((step.state() != StepState.QUEUED && step.state() != StepState.RETRY_WAIT)
				|| step.nextAttemptAt().isAfter(now)) return new Claim(ClaimStatus.NOT_READY, null);
		var earlier = mapper.steps(job.ownerId(), job.id()).stream().filter(item -> item.stepOrder() < step.stepOrder()).toList();
		if (earlier.stream().anyMatch(item -> item.state() != StepState.COMPLETED)) {
			throw new IllegalStateException("A job stage cannot run before its checkpoints are committed");
		}
		changed(mapper.claimStep(step, worker, now.plus(JobRules.LEASE), now));
		state(job, JobState.RUNNING, now);
		return new Claim(ClaimStatus.ACQUIRED, new Lease(event, worker, step.generation() + 1, step.name(), locked.input().content(),
			earlier.stream().map(item -> new Checkpoint(item.name(), item.resultId(), item.resultJson())).toList()));
	}

	public boolean renew(@NotNull Lease lease) {
		checkEvent(lease.event());
		var locked = lock(lease.event().jobId(), null);
		var step = step(locked.job(), lease.event().stepId());
		var now = mapper.now();
		if (!JobRules.current(lease, locked.job(), step, locked.input(), now)) return false;
		changed(mapper.renew(step, now.plus(JobRules.LEASE), now));
		return true;
	}

	public FinishStatus complete(@NotNull Lease lease, @NotNull String result) {
		JobRules.object(result, json);
		checkEvent(lease.event());
		var before = mapper.workerJob(lease.event().jobId());
		var publishable = true;
		if (publicationGuards != null) {
			for (var guard : publicationGuards.orderedStream().toList()) {
				if (!guard.lockAndValidate(before, result)) publishable = false;
			}
		}
		var locked = lock(lease.event().jobId(), null);
		var job = locked.job();
		var step = step(job, lease.event().stepId());
		if (step.state() == StepState.COMPLETED && step.generation() == lease.generation()) {
			if (!publishable || !locked.input().available() || locked.input().revision() != job.inputRevision()) return FinishStatus.STALE;
			if (!step.resultJson().equals(result)) throw conflict("JOB_RESULT_CONFLICT", "已保存的阶段结果不会被覆盖。");
			return FinishStatus.DUPLICATE;
		}
		var now = mapper.now();
		if (!JobRules.current(lease, job, step, locked.input(), now)) return FinishStatus.STALE;
		if (!publishable) {
			stop(job, JobState.EXPIRED, StepState.EXPIRED, now);
			return FinishStatus.STALE;
		}
		changed(mapper.complete(step, UUID.randomUUID(), result, now));
		var next = mapper.steps(job.ownerId(), job.id()).stream().filter(item -> item.stepOrder() == step.stepOrder() + 1).findFirst();
		if (next.isPresent()) {
			changed(mapper.unblock(next.get().id(), now));
			enqueue(job.ownerId(), job.id(), next.get().id(), 1, now, now);
		}
		state(job, next.isPresent() ? JobState.QUEUED : JobState.COMPLETED, now);
		return FinishStatus.COMMITTED;
	}

	public FinishStatus fail(@NotNull Lease lease, @NotNull Failure failure) {
		checkEvent(lease.event());
		var locked = lock(lease.event().jobId(), null);
		var step = step(locked.job(), lease.event().stepId());
		var now = mapper.now();
		if (!JobRules.current(lease, locked.job(), step, locked.input(), now)) return FinishStatus.STALE;
		failLocked(locked.job(), step, failure, now);
		return FinishStatus.COMMITTED;
	}

	public boolean recover(@NotNull UUID id) {
		var locked = lock(id, null);
		if (JobRules.terminal(locked.job().state())) return false;
		var now = mapper.now();
		for (var step : mapper.steps(locked.job().ownerId(), id)) {
			if (step.state() == StepState.RUNNING && !step.leaseUntil().isAfter(now)) {
				failLocked(locked.job(), step, Failure.LEASE_EXPIRED, now);
				return true;
			}
		}
		return false;
	}

	public PublishState deferDelivery(@NotNull Envelope event) {
		checkEvent(event);
		var locked = lock(event.jobId(), null);
		var job = locked.job();
		var step = step(job, event.stepId());
		if (JobRules.terminal(job.state()) || !locked.input().available()
				|| locked.input().revision() != job.inputRevision() || step.attempt() + 1 != event.attempt()
				|| (step.state() != StepState.QUEUED && step.state() != StepState.RETRY_WAIT)) return null;
		var row = mapper.outboxForUpdate(event.eventId());
		if (row.state() == PublishState.PENDING || row.state() == PublishState.FAILED) return row.state();
		var now = mapper.now();
		var due = step.nextAttemptAt().isAfter(now) ? step.nextAttemptAt() : now;
		var state = row.publishAttempts() < row.publishLimit() ? PublishState.PENDING : PublishState.FAILED;
		// Invalidate an in-flight publisher too: its late confirm must not erase the durable deferral.
		changed(mapper.deferPublication(row, state, state == PublishState.PENDING ? due : null, now));
		observe(job, JobChangeListener.Change.DISPATCH);
		return state;
	}

	@Transactional(readOnly = true)
	public java.util.List<UUID> expiredJobs(@Min(1) @Max(100) int limit) { return mapper.expiredJobs(limit); }

	private void failLocked(JobRow job, Step step, Failure failure, Instant now) {
		var retry = JobRules.retryable(failure) && step.attempt() < step.maxAttempts();
		var due = retry ? now.plus(JobRules.backoff(step.attempt())) : null;
		changed(mapper.fail(step, retry ? StepState.RETRY_WAIT : StepState.FAILED, due, failure, now));
		if (retry) enqueue(job.ownerId(), job.id(), step.id(), step.attempt() + 1, due, now);
		else mapper.stopSteps(job.ownerId(), job.id(), StepState.CANCELLED, now);
		state(job, retry ? JobState.RETRY_WAIT : JobState.FAILED, now);
	}

	private void enqueue(UUID owner, UUID job, UUID step, int attempt, Instant due, Instant now) {
		mapper.enqueue(UUID.randomUUID(), owner, job, step, attempt, due, now);
	}

	private void stop(JobRow job, JobState state, StepState steps, Instant now) {
		mapper.stopSteps(job.ownerId(), job.id(), steps, now);
		state(job, state, now);
	}

	private void state(JobRow job, JobState state, Instant now) {
		changed(mapper.state(job, state, now));
		observe(job, JobChangeListener.Change.STATE);
	}
	private void observe(JobRow job, JobChangeListener.Change change) {
		if (changeListeners != null) changeListeners.orderedStream().forEach(listener -> listener.changed(job.ownerId(), job.id(), change));
	}

	private record Locked(JobRow job, InputSnapshot input) {}

	private Locked lock(UUID id, UUID owner) {
		var found = mapper.workerJob(id);
		if (found == null || (owner != null && !owner.equals(found.ownerId()))) throw AppException.notFound();
		// All job mutations take input -> job -> step locks, including cancellation and invalidation.
		var input = mapper.inputForUpdate(found.ownerId(), found.inputSnapshotId());
		var job = mapper.jobForUpdate(found.ownerId(), id);
		return new Locked(job, input);
	}

	private Step step(JobRow job, UUID id) {
		var step = mapper.stepForUpdate(job.ownerId(), job.id(), id);
		if (step == null) throw new IllegalStateException("Missing durable job stage");
		return step;
	}

	private void checkEvent(Envelope event) {
		if (event.eventId() == null || !event.equals(mapper.envelope(event.eventId()))) {
			throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_JOB_EVENT", "任务消息与持久记录不一致。");
		}
	}

	private static UUID requestId() {
		var request = MDC.get("request_id");
		return request == null ? UUID.randomUUID() : UUID.fromString(request);
	}

	private static void changed(int count) { if (count != 1) throw AppException.conflict(); }
	private static AppException conflict(String code, String message) { return new AppException(HttpStatus.CONFLICT, code, message); }
}
