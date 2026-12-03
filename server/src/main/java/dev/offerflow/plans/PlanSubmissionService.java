package dev.offerflow.plans;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Objects;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.calendar.*;
import dev.offerflow.common.*;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.learning.*;
import dev.offerflow.reminders.ReminderService;
import dev.offerflow.plans.PlanModels.*;

@Service
@Validated
public class PlanSubmissionService {
	private static final Logger log = LoggerFactory.getLogger(PlanSubmissionService.class);
	private static final Duration LEASE = Duration.ofSeconds(30);
	private final PlanMapper mapper;
	private final PlanService plans;
	private final PlanSources sources;
	private final CalendarService calendar;
	private final LearningService learning;
	private final ReminderService reminders;
	private final IdempotencyMapper idempotency;
	private final JobMapper jobs;
	private final JsonMapper json;
	private final TransactionTemplate transaction;
	public PlanSubmissionService(PlanMapper mapper, PlanService plans, PlanSources sources, CalendarService calendar,
			LearningService learning, ReminderService reminders, IdempotencyMapper idempotency, JobMapper jobs,
			JsonMapper json, PlatformTransactionManager transactions) {
		this.mapper = mapper; this.plans = plans; this.sources = sources; this.calendar = calendar; this.learning = learning;
		this.reminders = reminders; this.idempotency = idempotency; this.jobs = jobs; this.json = json;
		this.transaction = new TransactionTemplate(transactions);
		transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
	}
	private record Command(UUID planId, Submit body) {}
	private record Admission(Submission submission, boolean execute) {}

	// Admission commits before execution; no outer transaction may retain a pooled connection.
	@Transactional(propagation = Propagation.NEVER)
	public SubmissionView submit(@NotNull UUID owner, @NotNull UUID plan, @NotNull UUID key, @NotNull @Valid Submit request) {
		var admitted = Objects.requireNonNull(transaction.execute(status -> admit(owner, plan, key, request)));
		if (!admitted.execute()) return view(admitted.submission());
		try {
			return Objects.requireNonNull(transaction.execute(status -> commit(admitted.submission(), request)));
		} catch (RuntimeException failure) {
			var problem = failure instanceof AppException rejected ? rejected.code() : "SUBMISSION_FAILED";
			try {
				transaction.executeWithoutResult(status -> mapper.failSubmission(admitted.submission(), problem, jobs.now()));
			} catch (RuntimeException recordingFailure) {
				failure.addSuppressed(recordingFailure);
				log.atError().addKeyValue("event", "plan_failure_recording_failed").addKeyValue("submission_id", admitted.submission().id())
					.addKeyValue("error_type", recordingFailure.getClass().getName()).log("Submission remains recoverable through its persisted lease");
			}
			throw failure;
		}
	}

	@Transactional(readOnly = true)
	public SubmissionView get(UUID owner, UUID id) {
		var row = mapper.submission(owner, id);
		if (row == null) throw AppException.notFound();
		return view(row);
	}

	private Admission admit(UUID owner, UUID plan, UUID key, Submit request) {
		var hash = RequestHash.of(json, new Command(plan, request));
		var candidate = UUID.randomUUID();
		idempotency.reserve(owner, "SUBMIT_PLAN", key, hash, candidate, jobs.now());
		var previous = idempotency.replay(owner, "SUBMIT_PLAN", key);
		if (!hash.equals(previous.requestHash())) throw ApprovalPolicy.conflict("IDEMPOTENCY_CONFLICT");
		var now = jobs.now();
		if (candidate.equals(previous.resultId())) {
			if (mapper.confirmation(owner, plan, request.confirmationId()) == null) throw AppException.notFound();
			var row = new Submission(candidate, owner, plan, request.confirmationId(), hash, SubmissionState.PROCESSING,
				UUID.randomUUID(), now.plus(LEASE), null, null, now, now);
			mapper.insertSubmission(row);
			return new Admission(row, true);
		}
		var row = mapper.submission(owner, previous.resultId());
		if (row == null || !row.requestHash().equals(hash)) throw new IllegalStateException("Submission idempotency binding changed");
		if (row.state() == SubmissionState.COMPLETED
				|| (row.state() == SubmissionState.PROCESSING && now.isBefore(row.leaseUntil()))) return new Admission(row, false);
		try {
			row = mapper.tryLockSubmission(owner, row.id());
		} catch (CannotAcquireLockException busy) {
			return new Admission(row, false);
		}
		if (row.state() == SubmissionState.COMPLETED) return new Admission(row, false);
		var token = UUID.randomUUID();
		PlanService.changed(mapper.restartSubmission(owner, row.id(), token, now.plus(LEASE), now));
		return new Admission(mapper.submission(owner, row.id()), true);
	}

	private SubmissionView commit(Submission admitted, Submit request) {
		var submission = mapper.lockSubmission(admitted.ownerId(), admitted.id());
		if (submission.state() != SubmissionState.PROCESSING || !submission.attemptToken().equals(admitted.attemptToken())) {
			return view(submission);
		}
		var owner = submission.ownerId();
		var before = mapper.row(owner, submission.planId());
		if (before == null) throw AppException.notFound();
		if (before.state() == State.SOURCE_UNAVAILABLE) throw ApprovalPolicy.conflict("PLAN_SOURCE_UNAVAILABLE");
		var context = sources.lock(owner, before.analysisId());
		var row = mapper.lock(owner, before.id());
		var confirmation = mapper.lockConfirmation(owner, row.id(), request.confirmationId());
		if (confirmation == null) throw AppException.notFound();
		ApprovalPolicy.confirmation(owner, row.id(), confirmation, request.binding(), jobs.now());
		ApprovalPolicy.binding(row.binding(), request.binding());
		plans.validateCurrent(row, context);
		var resources = new ArrayList<Resource>();
		for (var item : plans.draft(row).items()) {
			var task = learning.createTask(owner, UUID.randomUUID(),
				new LearningModels.TaskInput(item.title(), item.notes(), context.analysis().applicationId(), null));
			var slot = item.slot();
			var event = calendar.createEvent(owner, UUID.randomUUID(), new CalendarModels.EventInput(
				item.title(), CalendarModels.Kind.PREPARATION, slot.startsAt(), slot.endsAt(), slot.timeZone(),
				context.analysis().applicationId(), null, item.deadlineAt(), item.notes(), task.id()));
			var scheduled = reminders.selectForPreparation(owner, event.id(), item.reminderMinutes());
			mapper.resource(new ResourceRow(owner, row.id(), item.id(), task.id(), event.id(),
				RequestHash.of(json, item.title()), RequestHash.of(json, item.notes()), false, false, 0, null));
			resources.add(new Resource(item.id(), task.id(), event.id(), scheduled));
		}
		var now = jobs.now();
		ApprovalPolicy.confirmation(owner, row.id(), confirmation, request.binding(), now);
		PlanService.changed(mapper.consume(owner, confirmation.id(), now));
		PlanService.changed(mapper.state(row, State.SUBMITTED, now));
		var result = new Result(java.util.List.copyOf(resources), calendar.settings(owner).revision());
		PlanService.changed(mapper.completeSubmission(submission, json.writeValueAsString(result), now));
		return view(mapper.submission(owner, submission.id()));
	}

	private SubmissionView view(Submission row) {
		return new SubmissionView(row.id(), row.planId(), row.confirmationId(), row.state(),
			row.resultJson() == null ? null : json.readValue(row.resultJson(), Result.class), row.problem(), "/api/plan-submissions/" + row.id());
	}
}
