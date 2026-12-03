package dev.offerflow.plans;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import dev.offerflow.common.AppException;
import dev.offerflow.plans.PlanModels.*;
import static org.assertj.core.api.Assertions.*;

class ApprovalPolicyTest {
	private final UUID owner = UUID.randomUUID(), plan = UUID.randomUUID(), input = UUID.randomUUID();
	private final Instant now = Instant.parse("2026-12-04T08:00:00Z");
	private final Binding binding = new Binding(3L, input, "a".repeat(64), "b".repeat(64), 7L, "c".repeat(64));
	private Confirmation confirmation(Instant expires, Instant consumed, Instant invalidated) {
		return new Confirmation(UUID.randomUUID(), owner, plan, 3, input, binding.inputSha256(), binding.sourcesSha256(),
			7, binding.actionsSha256(), expires, consumed, invalidated, now.minusSeconds(60));
	}
	@ParameterizedTest @ValueSource(strings = {"owner", "plan", "revision", "input-id", "input-hash", "source", "calendar", "digest", "expiry", "consumed", "invalidated"})
	void everyBindingAndLifecycleConditionIsIndependentlyEnforced(String condition) {
		var request = new Binding(condition.equals("revision") ? 4L : 3L, condition.equals("input-id") ? UUID.randomUUID() : input,
			condition.equals("input-hash") ? "d".repeat(64) : binding.inputSha256(),
			condition.equals("source") ? "d".repeat(64) : binding.sourcesSha256(), condition.equals("calendar") ? 8L : 7L,
			condition.equals("digest") ? "d".repeat(64) : binding.actionsSha256());
		var confirmation = confirmation(condition.equals("expiry") ? now : now.plusSeconds(600),
			condition.equals("consumed") ? now : null, condition.equals("invalidated") ? now : null);
		var code = switch (condition) {
			case "owner", "plan" -> "NOT_FOUND";
			case "revision" -> "PLAN_REVISION_CONFLICT";
			case "input-id", "input-hash" -> "PLAN_INPUT_CHANGED";
			case "source" -> "PLAN_SOURCE_CHANGED";
			case "calendar" -> "CALENDAR_REVISION_CONFLICT";
			case "digest" -> "PLAN_ACTIONS_CHANGED";
			case "expiry" -> "CONFIRMATION_EXPIRED";
			case "consumed" -> "CONFIRMATION_CONSUMED";
			case "invalidated" -> "CONFIRMATION_INVALIDATED";
			default -> throw new IllegalArgumentException(condition);
		};
		assertThatExceptionOfType(AppException.class).isThrownBy(() -> ApprovalPolicy.confirmation(
			condition.equals("owner") ? UUID.randomUUID() : owner, condition.equals("plan") ? UUID.randomUUID() : plan,
			confirmation, request, now)).satisfies(error -> assertThat(error.code()).isEqualTo(code));
	}
	@Test void onlyAnExactUnconsumedUnexpiredServerBindingIsActive() {
		var confirmation = confirmation(now.plusSeconds(1), null, null);
		assertThatCode(() -> ApprovalPolicy.confirmation(owner, plan, confirmation, binding, now)).doesNotThrowAnyException();
		assertThat(ApprovalPolicy.view(confirmation, now).state()).isEqualTo(ConfirmationState.ACTIVE);
		assertThat(ApprovalPolicy.view(confirmation, now.plusSeconds(1)).state()).isEqualTo(ConfirmationState.EXPIRED);
	}
}
