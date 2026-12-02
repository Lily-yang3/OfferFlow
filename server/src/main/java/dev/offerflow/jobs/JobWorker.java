package dev.offerflow.jobs;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobModels.*;

public final class JobWorker {
	@FunctionalInterface public interface Handler { String execute(Lease lease); }
	public static final class WorkFailure extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final Failure code;
		public WorkFailure(Failure code) {
			super(Objects.requireNonNull(code).name());
			this.code = code;
		}
	}
	public record Receipt(ClaimStatus claim, FinishStatus persistence, Failure failure) {}
	private static final Logger log = LoggerFactory.getLogger(JobWorker.class);
	private final JobService jobs;
	private final Map<String, Handler> handlers;
	private final UUID worker;
	private final JsonMapper json;

	public JobWorker(JobService jobs, Map<String, Handler> handlers, UUID worker, JsonMapper json) {
		this.jobs = Objects.requireNonNull(jobs); this.handlers = Map.copyOf(handlers);
		this.worker = Objects.requireNonNull(worker); this.json = Objects.requireNonNull(json);
	}

	public Receipt process(Envelope event) {
		OutboxDispatcher.outsideTransaction();
		var claim = jobs.claim(event, worker);
		try (var trace = new JobLogContext(event)) {
			if (claim.status() != ClaimStatus.ACQUIRED) return recorded(new Receipt(claim.status(), null, null));
			var lease = claim.lease();
			try (var heartbeat = Executors.newSingleThreadScheduledExecutor(
					Thread.ofPlatform().daemon().name("offerflow-job-heartbeat").factory())) {
				var lost = new AtomicBoolean();
				var renewal = heartbeat.scheduleWithFixedDelay(() -> {
					if (lost.get()) return;
					try {
						if (!jobs.renew(lease)) lost.set(true);
					} catch (DataAccessException | TransactionException | AppException failure) {
						lost.set(true);
						try (var renewalTrace = new JobLogContext(event)) {
							log.atWarn().addKeyValue("event", "job_heartbeat_failed")
								.addKeyValue("error_type", failure.getClass().getSimpleName())
								.log("Worker stopped renewing its lease; a result will not be published by this execution");
						}
					}
				}, 10, 10, TimeUnit.SECONDS);
				try {
					var handler = handlers.get(lease.stepName());
					if (handler == null) throw new WorkFailure(Failure.UNSUPPORTED_STEP);
					var result = handler.execute(lease);
					try { JobRules.object(result, json); }
					catch (AppException invalid) { throw new WorkFailure(Failure.INVALID_RESULT); }
					return recorded(new Receipt(ClaimStatus.ACQUIRED,
						lost.get() ? FinishStatus.STALE : jobs.complete(lease, result), null));
				} catch (WorkFailure failure) {
					return recorded(new Receipt(ClaimStatus.ACQUIRED,
						lost.get() ? FinishStatus.STALE : jobs.fail(lease, failure.code), failure.code));
				} finally {
					renewal.cancel(false);
				}
			} catch (RuntimeException failure) {
				log.atError().addKeyValue("event", "job_execution_failed")
					.addKeyValue("error_type", failure.getClass().getSimpleName())
					.log("Execution stopped with an uncertain outcome; the durable lease must be recovered");
				throw failure;
			}
		}
	}

	private static Receipt recorded(Receipt receipt) {
		log.atInfo().addKeyValue("event", "job_execution")
			.addKeyValue("claim", receipt.claim()).addKeyValue("persistence", receipt.persistence())
			.addKeyValue("failure", receipt.failure()).log("Worker execution outcome");
		return receipt;
	}
}
