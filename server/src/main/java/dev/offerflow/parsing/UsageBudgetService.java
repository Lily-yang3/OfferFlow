package dev.offerflow.parsing;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.jobs.JobChangeListener;
import dev.offerflow.jobs.JobModels.Lease;
import dev.offerflow.parsing.ParsingModels.Problem;
import dev.offerflow.parsing.UsageModels.*;
import dev.offerflow.providers.ProviderFailure;
import dev.offerflow.recovery.RecoveryJournal;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class UsageBudgetService {
	public static final String RECONCILIATION_REQUIRED = "RECOVERY_USAGE_RECONCILIATION_REQUIRED";
	private static final Logger log = LoggerFactory.getLogger(UsageBudgetService.class);
	public static final int AGENT_CALLS = 8;
	public static final long AGENT_LIMIT = 8_000_000;
	public static final int OWNER_SLOTS = 2;
	public static final int GLOBAL_SLOTS = 4;
	public static final class CapacityUnavailable extends RuntimeException {
		private static final long serialVersionUID = 1L;
		public CapacityUnavailable() { super("USAGE_CONCURRENCY_LIMIT"); }
	}
	private final UsageMapper mapper;
	private final JobMapper jobs;
	private final LocalUsageProcess process;
	private final RecoveryJournal recovery;
	private ObjectProvider<JobChangeListener> changeListeners;
	public UsageBudgetService(UsageMapper mapper, JobMapper jobs, LocalUsageProcess process, RecoveryJournal recovery) {
		this.mapper = mapper; this.jobs = jobs; this.process = process; this.recovery = recovery;
	}
	@Autowired
	void changeListeners(ObjectProvider<JobChangeListener> listeners) { this.changeListeners = listeners; }

	public boolean usageReconciliationRequired() { return recovery.usageReconciliationRequired(); }

	public void requireProtocolUsage() {
		if (usageReconciliationRequired()) {
			reconciliationDenied();
			throw new AppException(HttpStatus.SERVICE_UNAVAILABLE, RECONCILIATION_REQUIRED,
				"Recovery may have rolled back incurred usage. Protocol calls remain blocked; no trusted reconciliation or unlock is implemented.");
		}
	}

	public void fenceProtocolUsage() {
		if (usageReconciliationRequired()) {
			reconciliationDenied();
			throw new ProviderFailure(ProviderFailure.Problem.DISABLED);
		}
	}

	private void requireUsage(Quote quote) {
		if (quote != null && ("USD".equals(quote.currency()) || "CNY".equals(quote.currency()))) requireProtocolUsage();
	}

	private static void reconciliationDenied() {
		log.atWarn().addKeyValue("event", "provider_usage_blocked").addKeyValue("error_code", RECONCILIATION_REQUIRED)
			.log("The restored ledger is not complete enough to admit another protocol call.");
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public Reservation reserve(ParsingModels.Row parse, Quote quote, Lease lease) {
		requireUsage(quote);
		acquire(parse.ownerId(), lease);
		return reserve(parse.ownerId(), parse.id(), null, parse.rootId(), parse.jobId(), 0, quote, lease,
			UsageBudgetRules.REQUEST_LIMIT, UsageBudgetRules.REQUEST_CALLS);
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public Reservation reserveAgent(UUID owner, UUID run, UUID job, int callIndex, Quote quote, Lease lease) {
		if (callIndex < 1 || callIndex > AGENT_CALLS) throw new ParsingFailure(Problem.BUDGET_EXCEEDED);
		if (quote != null && dev.offerflow.providers.LocalAsrSettings.CURRENCY.equals(quote.currency())) {
			throw new ParsingFailure(Problem.PROVIDER_DISABLED);
		}
		requireUsage(quote);
		acquire(owner, lease);
		return reserve(owner, null, run, run, job, callIndex, quote, lease, AGENT_LIMIT, AGENT_CALLS);
	}

	private Reservation reserve(UUID owner, UUID parse, UUID agent, UUID root, UUID job, int callIndex,
			Quote quote, Lease lease, long limit, int calls) {
		var amount = UsageBudgetRules.reserve(quote);
		var now = jobs.now();
		var day = now.atOffset(ZoneOffset.UTC).toLocalDate();
		var prefix = quote.limits() == null ? "demo" : quote.scope();
		var globalKey = prefix + ":global:" + day;
		var ownerKey = prefix + ":owner:" + owner + ":" + day;
		var requestKey = prefix + (agent == null ? ":request:" : ":agent:") + root;
		budget(globalKey, null, quote.limits() == null ? UsageBudgetRules.GLOBAL_LIMIT : quote.limits().globalDailyMicros(), 2000, amount);
		budget(ownerKey, owner, quote.limits() == null ? UsageBudgetRules.OWNER_LIMIT : quote.limits().ownerDailyMicros(), 200, amount);
		budget(requestKey, owner, quote.limits() == null ? limit : quote.limits().requestMicros(), calls, amount);
		if (agent == null && mapper.execution(owner, lease.event().stepId(), lease.generation()) != 0) {
			throw new ParsingFailure(Problem.EXECUTION_FAILED);
		}
		var reservation = new Reservation(UUID.randomUUID(), owner, parse, job,
			lease.event().stepId(), lease.generation(), lease.workerId(), lease.event().attempt(),
			globalKey, ownerKey, requestKey, quote.currency(), quote.priceVersion(), quote.unitPriceMicros(),
			quote.maximumUnits(), amount, State.RESERVED, null, null, null, now, null, agent, callIndex);
		mapper.insert(reservation);
		for (var key : keys(reservation)) changed(mapper.hold(key, amount));
		return reservation;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void acquire(UUID owner, Lease lease) {
		var job = jobs.workerJob(lease.event().jobId());
		if (job == null || !owner.equals(job.ownerId()) || !lease.event().equals(jobs.envelope(lease.event().eventId()))) {
			throw new IllegalStateException("Concurrency admission requires a trusted job lease");
		}
		var step = jobs.steps(owner, job.id()).stream().filter(item -> item.id().equals(lease.event().stepId())).findFirst().orElseThrow();
		if (!dev.offerflow.jobs.JobRules.current(lease, job, step, jobs.input(owner, job.inputSnapshotId()), jobs.now())) {
			throw new IllegalStateException("Concurrency admission requires a current job lease");
		}
		scope("global", GLOBAL_SLOTS);
		scope("owner:" + owner, OWNER_SLOTS);
		if (mapper.slot(owner, lease) == 1) return;
		if (mapper.heldSlots(null) >= GLOBAL_SLOTS || mapper.heldSlots(owner) >= OWNER_SLOTS) {
			throw new CapacityUnavailable();
		}
		mapper.insertSlot(owner, lease, process.token());
	}

	public void release(Lease lease) { mapper.releaseSlot(lease); }

	// Usage survives an invalidated lease/source. Protocol estimates are not provider invoices.
	public void settle(Reservation receipt, long actualUnits, Problem problem) {
		var amount = UsageBudgetRules.settle(receipt, actualUnits);
		var row = locked(receipt);
		if (row.state() == State.SETTLED) {
			if (!Objects.equals(row.actualUnits(), actualUnits) || !Objects.equals(row.settledMicros(), amount)
					|| row.problem() != problem) throw new IllegalStateException("Conflicting usage settlement");
			return;
		}
		if (row.reservedMicros() != 0 || amount != 0) {
			for (var key : keys(row)) changed(mapper.settleBudget(key, row.reservedMicros(), amount));
		}
		changed(mapper.settle(row, actualUnits, amount, problem, jobs.now()));
		observe(row);
	}

	public void unknown(Reservation receipt, Problem problem) {
		if (dev.offerflow.providers.LocalAsrSettings.CURRENCY.equals(receipt.currency())) {
			settle(receipt, 0, problem);
			return;
		}
		var row = locked(receipt);
		if (row.state() == State.UNKNOWN && row.problem() == problem) return;
		if (row.state() != State.RESERVED) throw new IllegalStateException("Conflicting unknown usage receipt");
		changed(mapper.unknown(row, problem));
		observe(row);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Summary summary(UUID owner, UUID root) {
		return summary(owner, root, new Quote(UsageBudgetRules.CURRENCY, UsageBudgetRules.PRICE_VERSION, UsageBudgetRules.UNIT_PRICE, 1));
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Summary summary(UUID owner, UUID root, Quote quote) {
		UsageBudgetRules.reserve(quote);
		var totals = mapper.totals(owner, root);
		var limit = quote.limits() == null ? UsageBudgetRules.REQUEST_LIMIT : quote.limits().requestMicros();
		var remaining = limit - totals.settledMicros() - totals.reservedMicros() - totals.unknownMicros();
		if (remaining < 0 || totals.calls() > UsageBudgetRules.REQUEST_CALLS) throw new IllegalStateException("Usage budget invariant failed");
		return new Summary(quote.currency(), limit, totals.settledMicros(),
			totals.reservedMicros(), totals.unknownMicros(), totals.calls(), UsageBudgetRules.REQUEST_CALLS, remaining);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Summary agentSummary(UUID owner, UUID run) {
		return agentSummary(owner, run, new Quote(UsageBudgetRules.CURRENCY, UsageBudgetRules.PRICE_VERSION, UsageBudgetRules.UNIT_PRICE, 1));
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Summary agentSummary(UUID owner, UUID run, Quote quote) {
		UsageBudgetRules.reserve(quote);
		var totals = mapper.agentTotals(owner, run);
		var limit = quote.limits() == null ? AGENT_LIMIT : quote.limits().requestMicros();
		var remaining = limit - totals.settledMicros() - totals.reservedMicros() - totals.unknownMicros();
		if (remaining < 0 || totals.calls() > AGENT_CALLS) throw new IllegalStateException("Agent usage invariant failed");
		return new Summary(quote.currency(), limit, totals.settledMicros(), totals.reservedMicros(),
			totals.unknownMicros(), totals.calls(), AGENT_CALLS, remaining);
	}

	private void scope(String key, int limit) {
		mapper.ensureScope(key, limit);
		if (mapper.lockScope(key) != limit) throw new IllegalStateException("Persistent concurrency policy differs from the shared limits");
	}

	private void budget(String key, UUID owner, long limit, int calls, long amount) {
		mapper.ensure(key, owner, limit, calls);
		var row = mapper.lockBudget(key);
		if (!Objects.equals(row.ownerId(), owner)) throw new IllegalStateException("Persistent usage owner changed");
		if (row.limitMicros() != limit || row.callLimit() != calls) throw new ParsingFailure(Problem.PRICE_UNKNOWN);
		UsageBudgetRules.admit(row, amount);
	}
	private Reservation locked(Reservation receipt) {
		var existing = mapper.row(receipt.ownerId(), receipt.id());
		if (existing == null) throw new IllegalStateException("Missing usage reservation");
		for (var key : keys(existing)) if (mapper.lockBudget(key) == null) throw new IllegalStateException("Missing usage budget");
		var row = mapper.lock(receipt.ownerId(), receipt.id());
		if (!Objects.equals(row.parseId(), receipt.parseId()) || !Objects.equals(row.agentRunId(), receipt.agentRunId())
				|| row.callIndex() != receipt.callIndex() || !row.jobId().equals(receipt.jobId())
				|| !row.stepId().equals(receipt.stepId()) || row.generation() != receipt.generation()
				|| !row.workerId().equals(receipt.workerId()) || row.reservedMicros() != receipt.reservedMicros()
				|| row.unitPriceMicros() != receipt.unitPriceMicros() || row.maximumUnits() != receipt.maximumUnits()) {
			throw new IllegalStateException("Usage receipt binding changed");
		}
		return row;
	}
	private static List<String> keys(Reservation row) { return List.of(row.globalKey(), row.ownerKey(), row.requestKey()); }
	private static void changed(int count) { if (count != 1) throw new IllegalStateException("Usage write did not affect its reserved row"); }
	private void observe(Reservation row) {
		if (row.agentRunId() != null && changeListeners != null) changeListeners.orderedStream()
			.forEach(listener -> listener.changed(row.ownerId(), row.jobId(), JobChangeListener.Change.USAGE));
	}
}
