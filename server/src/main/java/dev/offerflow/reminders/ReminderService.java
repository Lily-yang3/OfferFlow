package dev.offerflow.reminders;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.validation.annotation.Validated;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.applications.ApplicationModels.InterviewStatus;
import dev.offerflow.applications.ApplicationModels.InterviewView;
import dev.offerflow.calendar.CalendarMapper;
import dev.offerflow.calendar.CalendarModels;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.common.AppException;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.common.RequestHash;
import dev.offerflow.jobs.*;
import dev.offerflow.learning.LearningModels.TaskStatus;
import dev.offerflow.reminders.ReminderModels.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ReminderService {
	private static final Logger log = LoggerFactory.getLogger(ReminderService.class);
	private final ReminderMapper mapper;
	private final CalendarService calendar;
	private final CalendarMapper events;
	private final ApplicationMapper applications;
	private final ReminderSchedule schedule;
	private final JobService jobs;
	private final JobMapper jobMapper;
	private final IdempotencyMapper idempotency;
	private final JsonMapper json;

	public ReminderService(ReminderMapper mapper, CalendarService calendar, CalendarMapper events, ApplicationMapper applications,
			ReminderSchedule schedule, JobService jobs, JobMapper jobMapper, IdempotencyMapper idempotency, JsonMapper json) {
		this.mapper = mapper; this.calendar = calendar; this.events = events; this.applications = applications;
		this.schedule = schedule; this.jobs = jobs; this.jobMapper = jobMapper; this.idempotency = idempotency; this.json = json;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public SettingsView settings(UUID owner, UUID application, UUID interview) {
		var round = interview(owner, application, interview);
		var settings = settingsOrDefault(owner, application, interview);
		var event = round.calendarEventId() == null ? null : events.event(owner, round.calendarEventId());
		var rows = event == null ? List.<Row>of() : mapper.schedule(owner, event.id(), event.version());
		var now = jobMapper.now();
		return new SettingsView(round, settings.minutes(), settings.version(),
			rows.stream().map(row -> view(row, settings, rows, now)).toList());
	}

	public SettingsView save(@NotNull UUID owner, @NotNull UUID application, @NotNull UUID interview,
			@NotNull @Valid SettingsInput input) {
		ReminderRules.settings(input.minutes());
		calendar.lockForRelatedWrite(owner);
		var round = interview(owner, application, interview);
		if (round.status() != InterviewStatus.PLANNED && !input.minutes().isEmpty()) {
			throw conflict("INTERVIEW_NOT_PLANNED", "已完成或取消的轮次只能关闭提醒。");
		}
		mapper.ensureSettings(owner, application, interview, jobMapper.now());
		var settings = mapper.settings(owner, interview);
		if (settings.version() != input.version()) throw AppException.conflict();
		boolean hour = input.minutes().contains(60), day = input.minutes().contains(1440);
		if (hour != settings.oneHour() || day != settings.oneDay()) {
			changed(mapper.updateSettings(settings, hour, day, jobMapper.now()));
			schedule.interviewChanged(owner, interview);
		}
		return settings(owner, application, interview);
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public List<UUID> selectForPreparation(@NotNull UUID owner, @NotNull UUID eventId, @NotNull List<Integer> minutes) {
		ReminderRules.settings(minutes);
		calendar.lockForRelatedWrite(owner);
		var event = calendar.event(owner, eventId);
		if (event.kind() != CalendarModels.Kind.PREPARATION || event.learningTaskId() == null
				|| event.interviewId() != null || event.status() != CalendarModels.Status.SCHEDULED) {
			throw conflict("INVALID_REMINDER_EVENT", "准备提醒必须关联正式的学习任务日程。");
		}
		var settings = mapper.preparationSettings(owner, eventId);
		if (settings.oneHour() != minutes.contains(60) || settings.oneDay() != minutes.contains(1440)) {
			changed(mapper.updatePreparationSettings(owner, eventId, minutes.contains(60), minutes.contains(1440)));
			schedule.changed(owner, event);
		}
		return mapper.schedule(owner, eventId, event.version()).stream().map(Row::id).toList();
	}

	@Transactional(readOnly = true)
	public List<Candidate> candidates(@Min(1) @Max(50) int limit) { return mapper.candidates(limit); }

	public boolean advance(@NotNull UUID owner, @NotNull UUID id) {
		calendar.lockForRelatedWrite(owner);
		var row = locked(owner, id);
		if (row.state() != State.PENDING && row.state() != State.QUEUED && row.state() != State.FAILED) return false;
		var now = jobMapper.now();
		var settings = settingsFor(row);
		var ineligible = ineligible(row, settings, now);
		if (ineligible != null) return transition(row, ineligible, null, now);
		if (row.dueAt().isAfter(now)) return false;
		if (row.state() == State.PENDING) {
			enqueue(row);
			return true;
		}
		var job = jobs.lockForProjection(owner, row.jobId());
		now = jobMapper.now();
		ineligible = ineligible(row, settings, now);
		if (ineligible != null) return transition(row, ineligible, null, now);
		if (!job.inputAvailable()) return transition(row, State.FAILED, Problem.INPUT_UNAVAILABLE, now);
		if (job.state() == JobModels.JobState.COMPLETED) return materialize(row, job, now);
		if (job.failedDispatch() != null) return transition(row, State.FAILED, Problem.DISPATCH_FAILED, now);
		if (job.state() == JobModels.JobState.FAILED || job.state() == JobModels.JobState.CANCELLED || job.state() == JobModels.JobState.EXPIRED) {
			return transition(row, State.FAILED, Problem.EXECUTION_FAILED, now);
		}
		return false;
	}

	public String prepare(@NotNull JobModels.Lease lease) {
		if (!jobs.renew(lease)) throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		var job = jobMapper.workerJob(lease.event().jobId());
		var run = mapper.runByJob(job.ownerId(), job.id());
		if (run == null) throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		var row = mapper.row(job.ownerId(), run.reminderId());
		if (row == null || !job.id().equals(row.jobId()) || row.generation() != run.generation()
				|| (row.state() != State.QUEUED && row.state() != State.FAILED)) {
			throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		}
		if (!binding(row, run, jobMapper.input(job.ownerId(), job.inputSnapshotId()).content())) {
			throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		}
		return json.writeValueAsString(new Proof(row.id(), run.id(), row.generation()));
	}

	public View retry(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid VersionInput input) {
		calendar.lockForRelatedWrite(owner);
		var row = locked(owner, id);
		var candidate = UUID.randomUUID();
		var hash = RequestHash.of(json, List.of(id, input));
		idempotency.reserve(owner, "RETRY_REMINDER", key, hash, candidate, jobMapper.now());
		var previous = idempotency.replay(owner, "RETRY_REMINDER", key);
		if (!hash.equals(previous.requestHash())) throw conflict("IDEMPOTENCY_CONFLICT", "同一提交编号不能用于不同内容。");
		if (!candidate.equals(previous.resultId())) return currentView(row);
		if (row.version() != input.version()) throw AppException.conflict();
		if (row.state() != State.FAILED || ineligible(row, settingsFor(row), jobMapper.now()) != null) {
			throw conflict("REMINDER_NOT_RETRYABLE", "只有仍有效且未过开始时间的失败提醒可以恢复。");
		}
		var job = jobs.lockForProjection(owner, row.jobId());
		if (ineligible(row, settingsFor(row), jobMapper.now()) != null) {
			throw conflict("REMINDER_NOT_RETRYABLE", "提醒资格已过期，请读取最新状态。");
		}
		if (job.state() == JobModels.JobState.COMPLETED && job.inputAvailable() && row.problem() == Problem.DISPATCH_FAILED) {
			materialize(row, job, jobMapper.now());
		} else if (job.failedDispatch() != null) {
			jobs.retryDispatch(owner, job.id(), job.failedDispatch().id(), job.version());
			changed(mapper.queued(row, job.id(), jobMapper.now()));
		} else if (!job.inputAvailable() || job.state() == JobModels.JobState.FAILED || job.state() == JobModels.JobState.CANCELLED
				|| job.state() == JobModels.JobState.EXPIRED || row.problem() == Problem.INVALID_RESULT) {
			changed(mapper.reset(row, row.settingsVersion(), jobMapper.now()));
			enqueue(locked(owner, id));
		} else {
			throw conflict("REMINDER_NOT_RETRYABLE", "后台任务仍在处理，请刷新状态而不是重复创建。");
		}
		changed(idempotency.bindReservedResult(owner, "RETRY_REMINDER", key, candidate, id));
		return currentView(locked(owner, id));
	}

	private void enqueue(Row row) {
		var runId = UUID.randomUUID();
		var content = json.writeValueAsString(ReminderRules.input(row, runId));
		var job = jobs.submit(row.ownerId(), runId, new JobModels.Spec(ReminderRules.STEP, ReminderRules.PROCESSOR,
			content, List.of(ReminderRules.STEP), 3));
		var now = jobMapper.now();
		mapper.run(new Run(runId, row.ownerId(), row.id(), row.generation(), job.id()), now);
		changed(mapper.queued(row, job.id(), now));
	}

	private boolean materialize(Row row, JobModels.JobView job, Instant now) {
		var run = mapper.runByJob(row.ownerId(), job.id());
		var steps = jobMapper.steps(row.ownerId(), job.id());
		boolean valid = run != null && run.generation() == row.generation() && row.id().equals(run.reminderId())
			&& ReminderRules.STEP.equals(job.operation()) && ReminderRules.PROCESSOR.equals(job.processorVersion())
			&& steps.size() == 1 && ReminderRules.STEP.equals(steps.getFirst().name())
			&& steps.getFirst().state() == JobModels.StepState.COMPLETED
			&& binding(row, run, jobMapper.input(row.ownerId(), job.inputSnapshotId()).content());
		if (valid) {
			try {
				valid = new Proof(row.id(), run.id(), row.generation()).equals(json.readValue(steps.getFirst().resultJson(), Proof.class));
			} catch (JacksonException invalid) { valid = false; }
		}
		if (!valid) {
			log.atError().addKeyValue("event", "reminder_result_rejected").addKeyValue("reminder_id", row.id())
				.addKeyValue("job_id", job.id()).log("Reminder result is not bound to the current durable run");
			return transition(row, State.FAILED, Problem.INVALID_RESULT, now);
		}
		now = jobMapper.now();
		var ineligible = ineligible(row, settingsFor(row), now);
		if (ineligible != null) return transition(row, ineligible, null, now);
		if (mapper.insertNotice(row, UUID.randomUUID(), now) != 1) {
			now = jobMapper.now();
			if (!row.startsAt().isAfter(now)) return transition(row, State.EXPIRED, null, now);
			if (row.dueAt().isAfter(now)) return false;
			throw new IllegalStateException("Notification insert lost its locked reminder");
		}
		changed(mapper.state(row, State.GENERATED, null, now));
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override public void afterCommit() {
				log.atInfo().addKeyValue("event", "notification_generated").addKeyValue("reminder_id", row.id())
					.addKeyValue("job_id", job.id()).log("In-app notification persisted; this is not a read receipt");
			}
		});
		return true;
	}

	private boolean binding(Row row, Run run, String content) {
		try { return ReminderRules.input(row, run.id()).equals(json.readValue(content, Input.class)); }
		catch (JacksonException invalid) { return false; }
	}

	private State ineligible(Row row, Settings settings, Instant now) {
		var event = events.event(row.ownerId(), row.eventId());
		if (event == null || event.version() != row.eventVersion() || event.status() != CalendarModels.Status.SCHEDULED
				|| !Objects.equals(row.interviewId(), event.interviewId()) || !row.applicationId().equals(event.applicationId())
				|| !row.startsAt().equals(event.startsAt())) return State.SUPERSEDED;
		if (row.interviewId() != null) {
			if (interview(row.ownerId(), row.applicationId(), row.interviewId()).status() != InterviewStatus.PLANNED) return State.INACTIVE;
		} else {
			if (event.kind() != CalendarModels.Kind.PREPARATION || event.learningTaskId() == null) return State.SUPERSEDED;
			var task = events.taskLink(row.ownerId(), event.learningTaskId());
			if (task == null || (task.status() != TaskStatus.PENDING && task.status() != TaskStatus.IN_PROGRESS)) return State.INACTIVE;
		}
		if (settings == null || settings.version() != row.settingsVersion() || !settings.includes(row.offsetMinutes())) return State.DISABLED;
		if (!row.startsAt().isAfter(now)) return State.EXPIRED;
		if (ReminderRules.coalesced(row, settings, mapper.schedule(row.ownerId(), row.eventId(), row.eventVersion()), now)) return State.COALESCED;
		return null;
	}

	private View currentView(Row row) {
		return view(row, settingsFor(row),
			mapper.schedule(row.ownerId(), row.eventId(), row.eventVersion()), jobMapper.now());
	}
	private Settings settingsFor(Row row) {
		return row.interviewId() == null ? mapper.preparationSettings(row.ownerId(), row.eventId())
			: mapper.settings(row.ownerId(), row.interviewId());
	}
	private View view(Row row, Settings settings, List<Row> siblings, Instant now) {
		boolean retry = row.state() == State.FAILED && settings != null && settings.version() == row.settingsVersion()
			&& settings.includes(row.offsetMinutes()) && row.startsAt().isAfter(now) && !ReminderRules.coalesced(row, settings, siblings, now);
		return new View(row.id(), row.offsetMinutes(), row.dueAt(), row.state(), row.version(), row.problem(), row.generatedAt(), retry);
	}
	private boolean transition(Row row, State state, Problem problem, Instant now) {
		if (row.state() == state && Objects.equals(row.problem(), problem)) return false;
		changed(mapper.state(row, state, problem, now));
		return true;
	}
	private Settings settingsOrDefault(UUID owner, UUID application, UUID interview) {
		var value = mapper.settings(owner, interview);
		return value == null ? new Settings(owner, application, interview, false, false, 0) : value;
	}
	private InterviewView interview(UUID owner, UUID application, UUID interview) {
		var value = applications.findInterview(owner, application, interview);
		if (value == null) throw AppException.notFound();
		return value;
	}
	private Row locked(UUID owner, UUID id) {
		var row = mapper.lock(owner, id); if (row == null) throw AppException.notFound(); return row;
	}
	private static void changed(int count) { if (count != 1) throw AppException.conflict(); }
	private static AppException conflict(String code, String message) { return new AppException(HttpStatus.CONFLICT, code, message); }
}
