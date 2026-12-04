package dev.offerflow.parsing;

import dev.offerflow.parsing.ParsingModels.Problem;
import dev.offerflow.parsing.UsageModels.*;

final class UsageBudgetRules {
	static final String CURRENCY = "DEMO_CREDIT";
	static final String PRICE_VERSION = "demo-units-v1";
	static final long UNIT_PRICE = 1_000_000;
	static final long REQUEST_LIMIT = 600 * UNIT_PRICE;
	static final long OWNER_LIMIT = 1_000 * UNIT_PRICE;
	static final long GLOBAL_LIMIT = 10_000 * UNIT_PRICE;
	static final int REQUEST_CALLS = 6;
	private UsageBudgetRules() {}

	static long reserve(Quote quote) {
		if (quote != null && ("USD".equals(quote.currency()) || "CNY".equals(quote.currency()))) {
			var limits = quote.limits();
			var provider = "USD".equals(quote.currency()) ? "openai" : "dmxapi";
			if (quote.priceVersion() == null || !quote.priceVersion().matches(provider + "-[0-9a-f]{40}")
					|| quote.unitPriceMicros() == null || quote.unitPriceMicros() != 1
					|| quote.policyJson() == null || quote.policyJson().isBlank() || quote.policyJson().length() > 8000
					|| quote.scope() == null || !java.util.Set.of(provider, provider + "-loopback").contains(quote.scope())
					|| limits == null || limits.requestMicros() < 1 || limits.requestMicros() > limits.ownerDailyMicros()
					|| limits.ownerDailyMicros() > limits.globalDailyMicros() || limits.globalDailyMicros() > 1_000_000_000_000L) {
				throw new ParsingFailure(Problem.PRICE_UNKNOWN);
			}
			if (quote.maximumUnits() < 1 || quote.maximumUnits() > limits.requestMicros()) throw new ParsingFailure(Problem.BUDGET_EXCEEDED);
			return quote.maximumUnits();
		}
		if (quote == null || !CURRENCY.equals(quote.currency()) || !PRICE_VERSION.equals(quote.priceVersion())
				|| quote.unitPriceMicros() == null || quote.unitPriceMicros() != UNIT_PRICE) {
			throw new ParsingFailure(Problem.PRICE_UNKNOWN);
		}
		if (quote.limits() != null || quote.policyJson() != null || quote.scope() != null) throw new ParsingFailure(Problem.PRICE_UNKNOWN);
		if (quote.maximumUnits() < 1 || quote.maximumUnits() > 100) throw new ParsingFailure(Problem.INVALID_RESPONSE);
		return Math.multiplyExact(quote.maximumUnits(), quote.unitPriceMicros());
	}

	static void admit(Budget budget, long amount) {
		if (amount < 0 || budget.calls() >= budget.callLimit()
				|| amount > budget.limitMicros() - budget.heldMicros() - budget.settledMicros()) {
			throw new ParsingFailure(Problem.BUDGET_EXCEEDED);
		}
	}

	static long settle(Reservation reservation, long actualUnits) {
		if (actualUnits < 0 || actualUnits > reservation.maximumUnits()) throw new ParsingFailure(Problem.INVALID_RESPONSE);
		return Math.multiplyExact(actualUnits, reservation.unitPriceMicros());
	}
}
