package dev.offerflow.jobs;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobModels.*;

public final class JobRules {
	static final Duration LEASE = Duration.ofSeconds(30);
	static final int MAX_PUBLICATIONS = 8;
	private JobRules() {}

	static void validate(Spec spec, JsonMapper json) {
		object(spec.input(), json);
		if (new HashSet<>(spec.steps()).size() != spec.steps().size()) {
			throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_JOB_STEPS", "任务阶段名称不能重复。");
		}
	}

	static void object(String value, JsonMapper json) {
		if (value == null || value.length() > 20000) throw invalidContent();
		try {
			var node = json.readTree(value);
			if (node == null || !node.isObject()) throw invalidContent();
		} catch (JacksonException invalid) {
			throw invalidContent();
		}
	}

	private static AppException invalidContent() {
		return new AppException(HttpStatus.BAD_REQUEST, "INVALID_JOB_CONTENT", "任务输入或结果必须是长度受限的 JSON 对象。");
	}

	static Duration backoff(int attempt) {
		if (attempt < 1 || attempt > MAX_PUBLICATIONS) throw new IllegalArgumentException("Invalid retry attempt");
		return Duration.ofSeconds(Math.min(60, 1L << (attempt - 1)));
	}

	public static boolean terminal(JobState state) {
		return state == JobState.COMPLETED || state == JobState.FAILED || state == JobState.CANCELLED || state == JobState.EXPIRED;
	}

	static boolean retryable(Failure failure) {
		return failure == Failure.TRANSIENT_FAILURE || failure == Failure.LEASE_EXPIRED;
	}

	public static boolean current(Lease lease, JobRow job, Step step, InputSnapshot input, Instant now) {
		return job.state() == JobState.RUNNING && input.available() && input.revision() == job.inputRevision()
			&& input.id().equals(lease.event().inputSnapshotId()) && job.inputRevision() == lease.event().inputRevision()
			&& job.id().equals(lease.event().jobId()) && step.id().equals(lease.event().stepId())
			&& step.state() == StepState.RUNNING && step.generation() == lease.generation()
			&& step.attempt() == lease.event().attempt() && lease.workerId().equals(step.workerId())
			&& step.leaseUntil().isAfter(now);
	}
}
