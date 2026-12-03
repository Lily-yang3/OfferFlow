package dev.offerflow.agents;

import java.time.Duration;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.evidence.EvidenceModels;
import dev.offerflow.agents.AgentModels.*;

public final class DemoAgentModel implements AgentModel {
	private final JsonMapper json;
	public DemoAgentModel(JsonMapper json) { this.json = json; }

	@Override public ModelResponse request(ModelContext context) {
		if (context.run().scenario() == Scenario.TIMEOUT_UNKNOWN) throw new AgentFailure(Problem.TIMEOUT_UNKNOWN);
		if (context.run().scenario() == Scenario.SLOW_SUCCESS) {
			try { Thread.sleep(Duration.ofSeconds(4)); }
			catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				throw new AgentFailure(Problem.TIMEOUT_UNKNOWN);
			}
		}
		if (!context.missingInformation().isEmpty()) {
			return response(new Decision(DecisionKind.WAIT, null, null, context.missingInformation(),
				"Required inputs are missing. No complete analysis was produced."));
		}
		if (context.run().scenario() == Scenario.LOOP_MODELS) {
			return response(new Decision(DecisionKind.CONTINUE, null, null, null, "Synthetic model-limit probe; no report."));
		}
		if (context.run().scenario() == Scenario.LOOP_TOOLS) {
			return response(new Decision(DecisionKind.TOOLS, Collections.nCopies(5, tool("get_case_context", Map.of())),
				null, null, "Synthetic tool-limit probe; all calls still use the controlled gateway."));
		}
		var tools = context.actions().stream().filter(action -> action.kind() == Kind.TOOL && action.state() == ActionState.COMPLETED).toList();
		if (find(tools, "get_case_context").isEmpty()) return request("get_case_context", Map.of());
		if (find(tools, "search_evidence").isEmpty()) return request("search_evidence", Map.of("query", "", "per_source", 1));
		var search = json.readValue(find(tools, "search_evidence").orElseThrow().responseJson(), AgentTools.SearchResult.class);
		var details = tools.stream().filter(action -> "get_evidence_detail".equals(action.name()))
			.map(action -> json.readValue(action.responseJson(), EvidenceModels.Reference.class)).toList();
		var readIds = details.stream().map(EvidenceModels.Reference::id).toList();
		var unread = search.items().stream().filter(hit -> !readIds.contains(hit.evidenceId())).limit(5)
			.map(hit -> tool("get_evidence_detail", Map.of("evidence_id", hit.evidenceId(), "revision_id", hit.revisionId()))).toList();
		if (!unread.isEmpty()) return response(new Decision(DecisionKind.TOOLS, unread, null, null, "Read exact selected evidence revisions."));
		var range = Map.of("from", context.input().calendarFrom(), "to", context.input().calendarTo());
		if (find(tools, "get_calendar").isEmpty()) return request("get_calendar", range);
		if (find(tools, "propose_slots").isEmpty()) return request("propose_slots", Map.of(
			"from", context.input().calendarFrom(), "to", context.input().calendarTo(), "duration_minutes", 30, "deadline", context.input().calendarTo()));
		if (find(tools, "get_learning_history").isEmpty()) return request("get_learning_history", Map.of("limit", 5));
		var repaired = context.actions().stream().anyMatch(action -> action.kind() == Kind.MODEL && action.problem() == Problem.INVALID_STRUCTURE);
		if (context.run().scenario() == Scenario.INVALID_RESPONSE || (context.run().scenario() == Scenario.REPAIR_ONCE && !repaired)) {
			return new ModelResponse(1L, "{\"synthetic_invalid_structure\":true}");
		}
		var citations = details.stream().map(reference -> new Citation(reference.id(), reference.revision().id())).toList();
		var observations = details.stream().map(reference -> {
			var original = reference.item().text();
			var excerpt = shortText(original);
			var label = excerpt.length() < original.length() ? "truncated evidence excerpt" : "selected evidence text";
			return new Statement("SIMULATED: " + label + " is \"" + excerpt + "\".",
				List.of(new Citation(reference.id(), reference.revision().id())));
		}).toList();
		var report = new Report(1, AgentRules.VERSION, true, observations,
			List.of(new Statement("SIMULATED inference only: this deterministic adapter does not assess interview performance or source accuracy.", citations)),
			List.of(new Statement("Manually review the exact cited revisions before deciding on practice. Candidate slots are not confirmed tasks or calendar events.", citations)),
			context.limitations(), citations);
		return response(new Decision(DecisionKind.REPORT, null, report, null,
			"Deterministic simulated review; source references checked, no formal records written."));
	}

	private Optional<Action> find(List<Action> actions, String name) { return actions.stream().filter(action -> name.equals(action.name())).findFirst(); }
	private ModelResponse request(String name, Object args) {
		return response(new Decision(DecisionKind.TOOLS, List.of(tool(name, args)), null, null, "Request read-only tool: " + name));
	}
	private ToolRequest tool(String name, Object args) { return new ToolRequest(name, json.valueToTree(args)); }
	private ModelResponse response(Decision decision) { return new ModelResponse(1L, json.writeValueAsString(decision)); }
	private static String shortText(String value) {
		var end = Math.min(value.length(), 400);
		if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1)) && Character.isLowSurrogate(value.charAt(end))) end--;
		return value.substring(0, end);
	}
}
