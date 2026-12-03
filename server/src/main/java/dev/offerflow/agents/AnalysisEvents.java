package dev.offerflow.agents;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.*;

@Service
public class AnalysisEvents implements JobChangeListener {
	public static final int RETAINED = 128, BATCH = 16;
	public static final Duration RETENTION = Duration.ofHours(24);
	public enum Phase {
		EXECUTION_QUEUED, RUN_CHANGED, RUN_CANCELLED, MODEL_STARTED, TOOL_STARTED,
		MODEL_COMPLETED, TOOL_COMPLETED, MODEL_REJECTED, TOOL_REJECTED, ACTION_UNKNOWN,
		PROBLEM_RECORDED, JOB_QUEUED, JOB_RUNNING, JOB_RETRY_WAIT, JOB_COMPLETED,
		JOB_FAILED, JOB_CANCELLED, JOB_EXPIRED, DISPATCH_CHANGED, USAGE_CHANGED
	}
	public record Event(UUID runId, String sequence, Phase phase, long runVersion, long jobVersion,
		int executionSequence, int inputRevision, int actionSequence, Instant createdAt) {}
	public record Batch(String cursor, List<Event> events, boolean more, boolean terminal) {}

	private final AnalysisEventMapper events;
	private final AgentMapper agents;
	private final AgentReadAccess access;
	private final JobMapper jobs;
	private final Object transactionKey = new Object();
	public AnalysisEvents(AnalysisEventMapper events, AgentMapper agents, AgentReadAccess access, JobMapper jobs) {
		this.events = events; this.agents = agents; this.access = access; this.jobs = jobs;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void initialize(UUID owner, UUID run) { pending().forRun(owner, run).initialize = true; }

	@Transactional(propagation = Propagation.MANDATORY)
	public String cursor(UUID owner, UUID run) {
		var value = events.cursor(owner, run);
		if (value == null && TransactionSynchronizationManager.getResource(transactionKey) instanceof Changes changes) {
			var pending = changes.runs.get(owner + ":" + run);
			if (pending != null && pending.initialize) return "0";
		}
		if (value == null) throw new IllegalStateException("Missing analysis event cursor");
		return Long.toString(value);
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void record(UUID owner, UUID run, Phase phase) {
		var execution = agents.current(owner, run);
		if (execution == null) throw new IllegalStateException("Missing analysis execution");
		append(owner, run, execution, phase);
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void changed(UUID owner, UUID job, Change change) {
		var execution = agents.byJob(owner, job);
		if (execution == null) return;
		var phase = switch (change) {
			case STATE -> Phase.valueOf("JOB_" + jobs.job(owner, job).state().name());
			case DISPATCH -> Phase.DISPATCH_CHANGED;
			case USAGE -> Phase.USAGE_CHANGED;
		};
		append(owner, execution.runId(), execution, phase);
	}

	private void append(UUID owner, UUID run, AgentModels.Execution execution, Phase phase) {
		var row = agents.row(owner, run);
		if (!access.visible(row)) return;
		var changes = pending();
		if (changes.size == 512) throw new AppException(HttpStatus.CONFLICT, "ANALYSIS_EVENT_TRANSACTION_LIMIT",
			"本次事务的复盘变化过多，请缩小操作范围后重试。");
		var batch = changes.forRun(owner, run);
		if (batch.purge) return;
		batch.events.add(new Event(run, null, phase, row.version(),
			jobs.job(owner, execution.jobId()).version(), execution.sequence(),
			agents.input(owner, execution.inputId()).revision(), row.actionSequence(), jobs.now()));
		changes.size++;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Batch read(UUID owner, UUID run, String after) {
		var row = agents.row(owner, run);
		if (row == null) throw AppException.notFound();
		access.readable(row);
		var position = position(after);
		var latest = Long.parseLong(cursor(owner, run));
		if (position > latest) throw reset("EVENT_CURSOR_AHEAD", latest);
		var result = events.after(owner, run, position, jobs.now().minus(RETENTION), BATCH);
		var expected = position;
		for (var event : result) {
			if (Long.parseLong(event.sequence()) != ++expected) throw reset("EVENT_HISTORY_GAP", latest);
		}
		if (result.size() != Math.min(BATCH, latest - position)) throw reset("EVENT_HISTORY_GAP", latest);
		var execution = agents.current(owner, run);
		var job = jobs.job(owner, execution.jobId());
		var input = jobs.input(owner, job.inputSnapshotId());
		var terminal = row.cancelledAt() != null || JobRules.terminal(job.state()) || !input.available();
		return new Batch(Long.toString(latest), List.copyOf(result), expected < latest, terminal);
	}

	@Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
	public void confirmAccess(UUID owner, UUID run) {
		var row = agents.row(owner, run);
		if (row == null) throw AppException.notFound();
		access.readable(row);
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void purge(UUID owner, UUID run) {
		var changes = pending();
		var batch = changes.forRun(owner, run);
		changes.size -= batch.events.size();
		batch.events.clear();
		batch.purge = true;
	}

	private Changes pending() {
		if (!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive()) {
			throw new IllegalStateException("Analysis events require the business transaction");
		}
		if (TransactionSynchronizationManager.getResource(transactionKey) instanceof Changes existing) return existing;
		var created = new Changes();
		TransactionSynchronizationManager.bindResource(transactionKey, created);
		TransactionSynchronizationManager.registerSynchronization(created);
		return created;
	}
	private static final class Pending {
		final UUID owner, run;
		final List<Event> events = new ArrayList<>();
		boolean initialize, purge;
		Pending(UUID owner, UUID run) { this.owner = owner; this.run = run; }
	}
	private final class Changes implements TransactionSynchronization {
		final SortedMap<String, Pending> runs = new TreeMap<>();
		int size;
		Pending forRun(UUID owner, UUID run) {
			return runs.computeIfAbsent(owner + ":" + run, ignored -> new Pending(owner, run));
		}
		@Override public void suspend() { TransactionSynchronizationManager.unbindResource(transactionKey); }
		@Override public void resume() { TransactionSynchronizationManager.bindResource(transactionKey, this); }
		@Override public void beforeCommit(boolean readOnly) {
			if (readOnly) throw new IllegalStateException("Analysis changes cannot commit in a read-only transaction");
			// Capture phases when they happen, but acquire cursors only after the entire caller's business lock chain.
			var cutoff = jobs.now().minus(RETENTION);
			for (var batch : runs.values()) {
				if (batch.initialize) events.initialize(batch.owner, batch.run);
				var current = events.lock(batch.owner, batch.run);
				if (current == null) throw new IllegalStateException("Missing analysis event cursor");
				if (batch.purge) { events.purge(batch.owner, batch.run); continue; }
				long sequence = current;
				for (var event : batch.events) {
					sequence = Math.addExact(sequence, 1);
					events.insert(batch.owner, new Event(batch.run, Long.toString(sequence), event.phase(), event.runVersion(),
						event.jobVersion(), event.executionSequence(), event.inputRevision(), event.actionSequence(), event.createdAt()));
				}
				if (events.advance(batch.owner, batch.run, sequence) != 1) throw new IllegalStateException("Missing analysis event cursor");
				events.prune(batch.owner, batch.run, sequence - RETAINED, cutoff);
			}
		}
		@Override public void afterCompletion(int status) {
			if (TransactionSynchronizationManager.getResource(transactionKey) == this) TransactionSynchronizationManager.unbindResource(transactionKey);
		}
	}

	public static long position(String value) {
		if (value == null || !value.matches("0|[1-9][0-9]{0,18}")) throw invalidCursor();
		try { return Long.parseLong(value); }
		catch (NumberFormatException invalid) { throw invalidCursor(); }
	}
	private static AppException invalidCursor() {
		return new AppException(HttpStatus.BAD_REQUEST, "INVALID_EVENT_CURSOR", "事件游标须为规范的非负 64 位十进制整数。");
	}
	private static AppException reset(String code, long latest) {
		return new AppException(HttpStatus.CONFLICT, code, "事件历史不可连续恢复，请先重新读取当前运行快照。",
			Map.of("event_cursor", Long.toString(latest)));
	}
}
