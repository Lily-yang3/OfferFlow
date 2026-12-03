package dev.offerflow.plans;

import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import dev.offerflow.common.AppException;
import dev.offerflow.plans.PlanModels.*;

public final class ApprovalPolicy {
	private ApprovalPolicy() {}

	public static void binding(Binding actual, Binding expected) {
		if (!actual.planRevision().equals(expected.planRevision())) throw conflict("PLAN_REVISION_CONFLICT");
		if (!actual.inputId().equals(expected.inputId()) || !actual.inputSha256().equals(expected.inputSha256())) {
			throw conflict("PLAN_INPUT_CHANGED");
		}
		if (!actual.sourcesSha256().equals(expected.sourcesSha256())) throw conflict("PLAN_SOURCE_CHANGED");
		if (!actual.calendarRevision().equals(expected.calendarRevision())) throw conflict("CALENDAR_REVISION_CONFLICT");
		if (!actual.actionsSha256().equals(expected.actionsSha256())) throw conflict("PLAN_ACTIONS_CHANGED");
	}

	public static void confirmation(UUID owner, UUID plan, Confirmation confirmation, Binding request, Instant now) {
		if (!owner.equals(confirmation.ownerId()) || !plan.equals(confirmation.planId())) throw AppException.notFound();
		binding(confirmation.binding(), request);
		if (confirmation.consumedAt() != null) throw conflict("CONFIRMATION_CONSUMED");
		if (confirmation.invalidatedAt() != null) throw conflict("CONFIRMATION_INVALIDATED");
		if (!now.isBefore(confirmation.expiresAt())) throw conflict("CONFIRMATION_EXPIRED");
	}

	public static ConfirmationView view(Confirmation value, Instant now) {
		var state = value.consumedAt() != null ? ConfirmationState.CONSUMED
			: value.invalidatedAt() != null ? ConfirmationState.INVALIDATED
			: !now.isBefore(value.expiresAt()) ? ConfirmationState.EXPIRED : ConfirmationState.ACTIVE;
		return new ConfirmationView(value.id(), value.planId(), value.binding(), state, value.expiresAt());
	}

	public static AppException conflict(String code) {
		return new AppException(HttpStatus.CONFLICT, code,
			"计划、来源或确认条件已变化。请读取当前版本并明确重新确认；不会自动调整或重试提交。");
	}
}
