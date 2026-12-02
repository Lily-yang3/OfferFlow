package dev.offerflow.parsing;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.jobs.JobModels.Lease;
import dev.offerflow.parsing.ParsingModels.Problem;
import dev.offerflow.parsing.UsageModels.*;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class UsageBudgetService {
	private final UsageMapper mapper;
	private final JobMapper jobs;
	public UsageBudgetService(UsageMapper mapper, JobMapper jobs) { this.mapper = mapper; this.jobs = jobs; }

	@Transactional(propagation = Propagation.MANDATORY)
	public Reservation reserve(ParsingModels.Row parse, Quote quote, Lease lease) {
		var amount = UsageBudgetRules.reserve(quote);
		var now = jobs.now();
		var day = now.atOffset(ZoneOffset.UTC).toLocalDate();
		var globalKey = "demo:global:" + day;
		var ownerKey = "demo:owner:" + parse.ownerId() + ":" + day;
		var requestKey = "demo:request:" + parse.rootId();
		budget(globalKey, null, UsageBudgetRules.GLOBAL_LIMIT, 2000, amount);
		budget(ownerKey, parse.ownerId(), UsageBudgetRules.OWNER_LIMIT, 200, amount);
		budget(requestKey, parse.ownerId(), UsageBudgetRules.REQUEST_LIMIT, UsageBudgetRules.REQUEST_CALLS, amount);
		if (mapper.execution(parse.ownerId(), lease.event().stepId(), lease.generation()) != 0) {
			throw new ParsingFailure(Problem.EXECUTION_FAILED);
		}
		var reservation = new Reservation(UUID.randomUUID(), parse.ownerId(), parse.id(), parse.jobId(),
			lease.event().stepId(), lease.generation(), lease.workerId(), lease.event().attempt(),
			globalKey, ownerKey, requestKey, quote.currency(), quote.priceVersion(), quote.unitPriceMicros(),
			quote.maximumUnits(), amount, State.RESERVED, null, null, null, now, null);
		mapper.insert(reservation);
		for (var key : keys(reservation)) changed(mapper.hold(key, amount));
		return reservation;
	}

	// Usage is a fact of the invocation even when its job lease or source is no longer valid.
	public void settle(Reservation receipt, long actualUnits, Problem problem) {
		var amount = UsageBudgetRules.settle(receipt, actualUnits);
		var row = locked(receipt);
		if (row.state() == State.SETTLED) {
			if (!Objects.equals(row.actualUnits(), actualUnits) || !Objects.equals(row.settledMicros(), amount)
					|| row.problem() != problem) throw new IllegalStateException("Conflicting usage settlement");
			return;
		}
		for (var key : keys(row)) changed(mapper.settleBudget(key, row.reservedMicros(), amount));
		changed(mapper.settle(row, actualUnits, amount, problem, jobs.now()));
	}

	public void unknown(Reservation receipt, Problem problem) {
		var row = locked(receipt);
		if (row.state() == State.UNKNOWN && row.problem() == problem) return;
		if (row.state() != State.RESERVED) throw new IllegalStateException("Conflicting unknown usage receipt");
		changed(mapper.unknown(row, problem));
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Summary summary(UUID owner, UUID root) {
		var totals = mapper.totals(owner, root);
		var remaining = UsageBudgetRules.REQUEST_LIMIT - totals.settledMicros() - totals.reservedMicros() - totals.unknownMicros();
		if (remaining < 0 || totals.calls() > UsageBudgetRules.REQUEST_CALLS) throw new IllegalStateException("Usage budget invariant failed");
		return new Summary(UsageBudgetRules.CURRENCY, UsageBudgetRules.REQUEST_LIMIT, totals.settledMicros(),
			totals.reservedMicros(), totals.unknownMicros(), totals.calls(), UsageBudgetRules.REQUEST_CALLS, remaining);
	}

	private void budget(String key, UUID owner, long limit, int calls, long amount) {
		mapper.ensure(key, owner, limit, calls);
		var row = mapper.lockBudget(key);
		if (!Objects.equals(row.ownerId(), owner) || row.limitMicros() != limit || row.callLimit() != calls) {
			throw new IllegalStateException("Persistent usage policy differs from its fixed demo version");
		}
		UsageBudgetRules.admit(row, amount);
	}
	private Reservation locked(Reservation receipt) {
		var existing = mapper.row(receipt.ownerId(), receipt.id());
		if (existing == null) throw new IllegalStateException("Missing usage reservation");
		for (var key : keys(existing)) if (mapper.lockBudget(key) == null) throw new IllegalStateException("Missing usage budget");
		var row = mapper.lock(receipt.ownerId(), receipt.id());
		if (!row.parseId().equals(receipt.parseId()) || !row.jobId().equals(receipt.jobId())
				|| !row.stepId().equals(receipt.stepId()) || row.generation() != receipt.generation()
				|| !row.workerId().equals(receipt.workerId()) || row.reservedMicros() != receipt.reservedMicros()
				|| row.unitPriceMicros() != receipt.unitPriceMicros() || row.maximumUnits() != receipt.maximumUnits()) {
			throw new IllegalStateException("Usage receipt binding changed");
		}
		return row;
	}
	private static List<String> keys(Reservation row) { return List.of(row.globalKey(), row.ownerKey(), row.requestKey()); }
	private static void changed(int count) { if (count != 1) throw new IllegalStateException("Usage write did not affect its reserved row"); }
}
