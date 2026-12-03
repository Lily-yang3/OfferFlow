package dev.offerflow.parsing;

import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.*;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.UsageModels.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class UsageRecoveryService {
	private final UsageMapper mapper;
	private final JobMapper jobMapper;
	private final JobService jobs;
	private final LocalUsageProcess process;
	private final IdempotencyMapper idempotency;
	private final JsonMapper json;
	public UsageRecoveryService(UsageMapper mapper, JobMapper jobMapper, JobService jobs, LocalUsageProcess process,
			IdempotencyMapper idempotency, JsonMapper json) {
		this.mapper = mapper; this.jobMapper = jobMapper; this.jobs = jobs; this.process = process;
		this.idempotency = idempotency; this.json = json;
	}
	private record Command(UUID stepId, long generation, Recover input) {}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public SlotSummary slots(UUID owner) {
		return new SlotSummary(mapper.slots(owner), UsageBudgetService.OWNER_SLOTS, UsageBudgetService.GLOBAL_SLOTS,
			"Expired leases retain UNKNOWN slots. Recovery requires server-verified local process exit; usage charges are never reset.");
	}

	public Recovery recover(@NotNull UUID owner, @NotNull UUID step, @Min(1) long generation, @NotNull UUID key, @NotNull @Valid Recover input) {
		var id = UUID.randomUUID();
		var hash = RequestHash.of(json, new Command(step, generation, input));
		idempotency.reserve(owner, "RECOVER_USAGE_SLOT", key, hash, id, jobMapper.now());
		var previous = idempotency.replay(owner, "RECOVER_USAGE_SLOT", key);
		if (!hash.equals(previous.requestHash())) throw conflict("IDEMPOTENCY_CONFLICT");
		if (!id.equals(previous.resultId())) {
			var replay = mapper.recovery(owner, previous.resultId());
			if (replay == null) throw new IllegalStateException("Missing slot recovery audit");
			return replay;
		}
		var slot = mapper.slotRow(owner, step, generation);
		if (slot == null) throw AppException.notFound();
		var job = jobs.lockForProjection(owner, slot.jobId());
		if (job.version() != input.jobVersion() || !slot.workerId().equals(input.workerId())) throw AppException.conflict();
		if (!(job.operation().equals("material.parse") && job.processorVersion().equals("demo-v1"))
				&& !(job.operation().equals("agent.review") && job.processorVersion().equals("demo-agent-v1"))) {
			throw conflict("USAGE_TERMINATION_UNPROVEN");
		}
		var persisted = jobMapper.stepForUpdate(owner, job.id(), step);
		if (persisted.generation() == generation && persisted.state() == JobModels.StepState.RUNNING
				&& persisted.leaseUntil().isAfter(jobMapper.now())) throw conflict("USAGE_LEASE_ACTIVE");
		// Checking both the OS lock and PID/start identity is deliberately outside any model-controlled data.
		var proof = process.terminated(slot.runtimeToken());
		mapper.lockScope("global");
		mapper.lockScope("owner:" + owner);
		if (mapper.recoverSlot(slot) != 1) throw conflict("USAGE_SLOT_CHANGED");
		var recovery = new Recovery(id, owner, job.id(), step, generation, slot.workerId(), job.version(),
			slot.runtimeToken(), proof.processId(), proof.startedAt().toString(), "LOCAL_OS_LOCK_AND_PROCESS_EXIT", jobMapper.now());
		mapper.recordRecovery(recovery);
		jobs.recover(job.id());
		return recovery;
	}
	private static AppException conflict(String code) { return new AppException(HttpStatus.CONFLICT, code, "The exact invocation slot cannot be recovered in its current state."); }
}
