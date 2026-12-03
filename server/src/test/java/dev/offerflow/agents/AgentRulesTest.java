package dev.offerflow.agents;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.agents.AgentModels.*;
import static org.assertj.core.api.Assertions.*;

class AgentRulesTest {
	@Test void exactModelToolAndActivityLimitsAdmitTheLastActionButNeverNPlusOne() {
		assertThat(AgentRules.allowance(179_999, 0, Kind.MODEL, 7, 20)).isEqualTo(1);
		assertThat(AgentRules.allowance(0, 170_000, Kind.TOOL, 8, 19)).isEqualTo(10_000);
		fails(() -> AgentRules.allowance(0, 0, Kind.MODEL, 8, 0), Problem.MODEL_LIMIT);
		fails(() -> AgentRules.allowance(0, 0, Kind.TOOL, 0, 20), Problem.TOOL_LIMIT);
		fails(() -> AgentRules.allowance(179_999, 1, Kind.MODEL, 1, 1), Problem.ACTIVE_TIME_LIMIT);
		fails(() -> AgentRules.allowance(180_000, 0, Kind.TOOL, 1, 1), Problem.ACTIVE_TIME_LIMIT);
		assertThatThrownBy(() -> AgentRules.allowance(180_001, 0, Kind.MODEL, 0, 0)).isInstanceOf(IllegalStateException.class);
	}

	@Test void structuredOutputCannotBeEmptyUnsimulatedOrHaveUnboundCitations() {
		var citation = new Citation(UUID.randomUUID(), UUID.randomUUID());
		var statement = new Statement("Explicit synthetic statement", List.of(citation));
		var valid = new Report(1, AgentRules.VERSION, true, List.of(statement), List.of(statement), List.of(statement), List.of(), List.of(citation));
		assertThatCode(() -> AgentRules.report(valid)).doesNotThrowAnyException();
		fails(() -> AgentRules.report(new Report(1, AgentRules.VERSION, false, valid.observations(), valid.inferences(),
			valid.recommendations(), List.of(), valid.sources())), Problem.INVALID_STRUCTURE);
		fails(() -> AgentRules.report(new Report(1, AgentRules.VERSION, true, List.of(), valid.inferences(),
			valid.recommendations(), List.of(), valid.sources())), Problem.INVALID_STRUCTURE);
		fails(() -> AgentRules.report(new Report(1, AgentRules.VERSION, true, valid.observations(), valid.inferences(),
			valid.recommendations(), List.of(), List.of(new Citation(UUID.randomUUID(), UUID.randomUUID())))), Problem.INVALID_CITATION);
	}

	@Test void modelCannotIntroduceWriteToolsOrFakeImageInspection() {
		var args = JsonMapper.builder().build().createObjectNode();
		fails(() -> AgentRules.decision(new Decision(DecisionKind.TOOLS,
			List.of(new ToolRequest("confirm_plan", args)), null, null, "attempted write")), Problem.TOOL_NOT_ALLOWED);
		fails(() -> AgentRules.decision(new Decision(DecisionKind.TOOLS,
			List.of(new ToolRequest("inspect_image", args)), null, null, "attempted perception")), Problem.UNSUPPORTED_CAPABILITY);
		fails(() -> AgentRules.decision(new Decision(DecisionKind.WAIT, null, null, List.of(), "empty waiting")), Problem.INVALID_STRUCTURE);
	}

	@Test void interruptedAllowanceIsNotRoundedDownToFreeExecution() {
		var start = Instant.parse("2026-12-01T00:00:00Z");
		var action = new Action(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
			UUID.randomUUID(), 1, Kind.MODEL, AgentRules.VERSION, null, null, UUID.randomUUID(), 1,
			UUID.randomUUID(), UUID.randomUUID(), ActionState.STARTED, "{}", null, null, null, 30_000, null, start, null, null);
		assertThat(AgentRules.elapsed(action, start.plusNanos(1))).isEqualTo(1);
		assertThat(AgentRules.elapsed(action, start.plusMillis(30_000))).isEqualTo(30_000);
		assertThat(AgentRules.elapsed(action, start.plusSeconds(35))).isEqualTo(30_000);
		assertThatThrownBy(() -> AgentRules.elapsed(action, start.minusMillis(1))).isInstanceOf(IllegalStateException.class);
	}
	private static void fails(Runnable operation, Problem problem) {
		assertThatExceptionOfType(AgentFailure.class).isThrownBy(operation::run).satisfies(error -> assertThat(error.problem()).isEqualTo(problem));
	}
}
