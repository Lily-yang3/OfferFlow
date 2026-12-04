package dev.offerflow.agents;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.parsing.UsageBudgetService;
import dev.offerflow.parsing.UsageModels;
import dev.offerflow.providers.OpenAiSettings;
import dev.offerflow.providers.DmxApiSettings;
import dev.offerflow.providers.ProviderChoice;
import tools.jackson.databind.json.JsonMapper;

public final class AgentRules {
	public static final String VERSION = "demo-agent-v1";
	public static final int MODEL_LIMIT = UsageBudgetService.AGENT_CALLS;
	public static final int TOOL_LIMIT = 20;
	public static final long ACTIVE_LIMIT = 180_000;
	public static final List<String> TOOLS = List.of("get_case_context", "search_evidence", "get_evidence_detail",
		"get_calendar", "propose_slots", "get_learning_history");
	public static final Limits DEFAULTS = new Limits(MODEL_LIMIT, TOOL_LIMIT, ACTIVE_LIMIT,
		UsageBudgetService.OWNER_SLOTS, UsageBudgetService.GLOBAL_SLOTS);
	private AgentRules() {}

	public static long allowance(long active, long held, Kind kind, int models, int tools) {
		if (kind == Kind.MODEL && models >= MODEL_LIMIT) throw new AgentFailure(Problem.MODEL_LIMIT);
		if (kind == Kind.TOOL && tools >= TOOL_LIMIT) throw new AgentFailure(Problem.TOOL_LIMIT);
		if (active < 0 || held < 0 || active > ACTIVE_LIMIT || held > ACTIVE_LIMIT - active) {
			throw new IllegalStateException("Invalid durable activity accounting");
		}
		var remaining = ACTIVE_LIMIT - active - held;
		if (remaining == 0) throw new AgentFailure(Problem.ACTIVE_TIME_LIMIT);
		return Math.min(remaining, kind == Kind.MODEL ? 30_000 : 10_000);
	}

	public static long elapsed(Action action, Instant now) {
		var nanos = Duration.between(action.startedAt(), now).toNanos();
		if (nanos < 0) throw new IllegalStateException("Database activity clock moved backwards");
		return Math.min(action.allowanceMillis(), Math.max(1, Math.ceilDiv(nanos, 1_000_000)));
	}

	public static void decision(Decision decision) {
		decision(decision, VERSION, true);
	}
	public static void decision(Decision decision, String version, boolean simulated) {
		if (decision == null || decision.kind() == null || !text(decision.summary(), 500)) invalid();
		switch (decision.kind()) {
			case TOOLS -> {
				if (decision.tools() == null || decision.tools().isEmpty() || decision.tools().size() > 5
						|| decision.report() != null || decision.missingInformation() != null) invalid();
				for (var tool : decision.tools()) {
					if (tool == null || tool.name() == null) invalid();
					if ("inspect_image".equals(tool.name())) throw new AgentFailure(Problem.UNSUPPORTED_CAPABILITY);
					if (!TOOLS.contains(tool.name())) throw new AgentFailure(Problem.TOOL_NOT_ALLOWED);
					if (tool.arguments() == null || !tool.arguments().isObject()) throw new AgentFailure(Problem.INVALID_TOOL_ARGUMENTS);
				}
			}
			case CONTINUE -> {
				if (decision.tools() != null || decision.report() != null || decision.missingInformation() != null) invalid();
			}
			case WAIT -> {
				if (decision.tools() != null || decision.report() != null) invalid();
				strings(decision.missingInformation(), true);
			}
			case REPORT -> {
				if (decision.tools() != null || decision.missingInformation() != null) invalid();
				report(decision.report(), version, simulated);
			}
		}
	}

	public static void report(Report report) {
		report(report, VERSION, true);
	}
	public static void report(Report report, String version, boolean simulated) {
		if (report == null || report.schemaVersion() != 1 || !version.equals(report.modelVersion()) || report.simulated() != simulated
				|| !(VERSION.equals(version) && simulated || OpenAiSettings.REVIEW_VERSION.equals(version)
					|| DmxApiSettings.REVIEW_VERSION.equals(version))) invalid();
		var sources = citations(report.sources(), true);
		statements(report.observations(), sources, true);
		statements(report.inferences(), sources, true);
		statements(report.recommendations(), sources, true);
		if (!VERSION.equals(version) && report.recommendations().size() > 10) invalid();
		strings(report.missingInformation(), false);
		var used = new HashSet<Citation>();
		for (var group : List.of(report.observations(), report.inferences(), report.recommendations())) {
			for (var item : group) used.addAll(item.citations());
		}
		if (!used.equals(sources)) throw new AgentFailure(Problem.INVALID_CITATION);
	}

	public static UsageModels.Quote quote(Row run, JsonMapper json) {
		if (VERSION.equals(run.modelVersion()) && run.quoteJson() == null) return new UsageModels.Quote("DEMO_CREDIT", "demo-units-v1", 1_000_000L, 1);
		var provider = ProviderChoice.review(run.modelVersion());
		if (!provider.protocol() || run.quoteJson() == null) throw new IllegalStateException("Unsupported agent pricing binding");
		var quote = json.readValue(run.quoteJson(), UsageModels.Quote.class);
		if (!provider.currency().equals(quote.currency()) || quote.unitPriceMicros() == null || quote.unitPriceMicros() != 1) {
			throw new IllegalStateException("Invalid agent pricing binding");
		}
		return quote;
	}
	public static boolean simulated(Row run, JsonMapper json) { return quote(run, json).simulated(); }

	private static void statements(List<Statement> values, Set<Citation> sources, boolean required) {
		if (values == null || values.size() > 12 || (required && values.isEmpty())) invalid();
		for (var statement : values) {
			if (statement == null || !text(statement.text(), 1000)) invalid();
			if (!sources.containsAll(citations(statement.citations(), true))) throw new AgentFailure(Problem.INVALID_CITATION);
		}
	}
	private static Set<Citation> citations(List<Citation> values, boolean required) {
		if (values == null || values.size() > 20 || (required && values.isEmpty())) invalid();
		var result = new HashSet<Citation>();
		for (var citation : values) {
			if (citation == null || citation.evidenceId() == null || citation.revisionId() == null || !result.add(citation)) {
				throw new AgentFailure(Problem.INVALID_CITATION);
			}
		}
		return result;
	}
	private static void strings(List<String> values, boolean required) {
		if (values == null || values.size() > 20 || (required && values.isEmpty())) invalid();
		for (var value : values) if (!text(value, 500)) invalid();
	}
	private static boolean text(String value, int max) {
		return value != null && !value.isBlank() && value.length() <= max && value.indexOf('\0') < 0;
	}
	private static void invalid() { throw new AgentFailure(Problem.INVALID_STRUCTURE); }
}
