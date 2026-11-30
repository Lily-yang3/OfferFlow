package dev.offerflow.learning;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.applications.ApplicationModels.Created;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.common.AppException;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.common.ListQuery;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.common.PageCursor;
import dev.offerflow.common.RequestHash;
import dev.offerflow.learning.LearningModels.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class LearningService {
	private final LearningMapper mapper;
	private final ApplicationMapper applications;
	private final CalendarService calendar;
	private final IdempotencyMapper idempotency;
	private final Clock clock;
	private final JsonMapper json;

	public LearningService(LearningMapper mapper, ApplicationMapper applications, CalendarService calendar,
			IdempotencyMapper idempotency, Clock clock, JsonMapper json) {
		this.mapper = mapper;
		this.applications = applications;
		this.calendar = calendar;
		this.idempotency = idempotency;
		this.clock = clock;
		this.json = json;
	}

	@Transactional(readOnly = true)
	public Question question(UUID owner, UUID id) {
		var result = mapper.question(owner, id);
		if (result == null) throw AppException.notFound();
		return result;
	}

	@Transactional(readOnly = true)
	public Page<QuestionSummary> questions(UUID owner, UUID application, String query, String cursor, int limit) {
		checkApplication(owner, application);
		return ListQuery.page(mapper.questions(owner, application, ListQuery.search(query), PageCursor.decode(cursor), limit + 1),
			limit, row -> new PageCursor(row.createdAt(), row.id()));
	}

	public Created createQuestion(@NotNull UUID owner, @NotNull UUID key, @NotNull @Valid QuestionInput input) {
		calendar.lockForRelatedWrite(owner);
		var hash = RequestHash.of(json, input);
		var previous = replay(owner, "CREATE_LEARNING_QUESTION", key, hash);
		if (previous != null) return previous;
		checkApplication(owner, input.applicationId());
		if (input.interviewId() != null) {
			if (input.applicationId() == null) throw invalid("INVALID_QUESTION_SOURCE", "关联轮次时也需选择它所属的投递。");
			if (applications.findInterview(owner, input.applicationId(), input.interviewId()) == null) throw AppException.notFound();
		}
		var id = UUID.randomUUID();
		var now = clock.instant();
		idempotency.claim(owner, "CREATE_LEARNING_QUESTION", key, hash, id, now);
		mapper.insertQuestion(owner, id, input, now);
		return new Created(id);
	}

	private record AnswerRequest(UUID questionId, AnswerInput input) {}

	public Created addAnswer(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid AnswerInput input) {
		calendar.lockForRelatedWrite(owner);
		var hash = RequestHash.of(json, new AnswerRequest(id, input));
		var previous = replay(owner, "ADD_LEARNING_ANSWER", key, hash);
		if (previous != null) return previous;
		var current = mapper.questionForUpdate(owner, id);
		if (current == null) throw AppException.notFound();
		checkVersion(current.version(), input.version());
		var now = clock.instant();
		var answer = UUID.randomUUID();
		if (mapper.reserveAnswer(owner, id, input.version(), now) != 1) throw AppException.conflict();
		idempotency.claim(owner, "ADD_LEARNING_ANSWER", key, hash, answer, now);
		mapper.insertAnswer(owner, id, answer, input.version() + 1, input, now);
		return new Created(answer);
	}

	@Transactional(readOnly = true)
	public AnswerRevision answer(UUID owner, UUID question, UUID id) {
		var result = mapper.answer(owner, question, id);
		if (result == null) throw AppException.notFound();
		return result;
	}

	@Transactional(readOnly = true)
	public AnswerPage answers(UUID owner, UUID id, Long before, int limit) {
		question(owner, id);
		var rows = mapper.answers(owner, id, before, limit + 1);
		var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
		return new AnswerPage(items, rows.size() > limit ? items.getLast().revision() : null);
	}

	@Transactional(readOnly = true)
	public Task task(UUID owner, UUID id) {
		var result = mapper.task(owner, id);
		if (result == null) throw AppException.notFound();
		return result;
	}

	@Transactional(readOnly = true)
	public Page<Task> tasks(UUID owner, TaskFilter filter, UUID application, UUID question, String query, String cursor, int limit) {
		checkApplication(owner, application);
		if (question != null) question(owner, question);
		return ListQuery.page(mapper.tasks(owner, filter, application, question, ListQuery.search(query), PageCursor.decode(cursor), limit + 1),
			limit, row -> new PageCursor(row.createdAt(), row.id()));
	}

	public Created createTask(@NotNull UUID owner, @NotNull UUID key, @NotNull @Valid TaskInput input) {
		calendar.lockForRelatedWrite(owner);
		var hash = RequestHash.of(json, input);
		var previous = replay(owner, "CREATE_LEARNING_TASK", key, hash);
		if (previous != null) return previous;
		checkApplication(owner, input.applicationId());
		if (input.questionId() != null) {
			var question = question(owner, input.questionId());
			if (question.applicationId() != null && !question.applicationId().equals(input.applicationId())) {
				throw invalid("INVALID_TASK_SOURCE", "该问题属于另一条投递，请使用问题所属投递创建任务。");
			}
		}
		var id = UUID.randomUUID();
		var now = clock.instant();
		idempotency.claim(owner, "CREATE_LEARNING_TASK", key, hash, id, now);
		mapper.insertTask(owner, id, input, now);
		return new Created(id);
	}

	public Task editTask(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid EditTask input) {
		calendar.lockForRelatedWrite(owner);
		checkVersion(lockedTask(owner, id).version(), input.version());
		if (mapper.editTask(owner, id, input, clock.instant()) != 1) throw AppException.conflict();
		return lockedTask(owner, id);
	}

	public Task changeStatus(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid ChangeTaskStatus input) {
		calendar.lockForRelatedWrite(owner);
		var current = lockedTask(owner, id);
		checkVersion(current.version(), input.version());
		if (input.status() != TaskStatus.COMPLETED && (input.actualMinutes() != null || input.completionNotes() != null)) {
			throw invalid("INVALID_COMPLETION", "只有明确记录完成时才能填写实际用时和完成说明。");
		}
		if (current.status() == input.status()) {
			if (current.status() == TaskStatus.COMPLETED) {
				var fact = mapper.latestCompletionForUpdate(owner, id);
				if (fact == null) throw new IllegalStateException("Missing task completion record.");
				if (!Objects.equals(fact.actualMinutes(), input.actualMinutes()) || !Objects.equals(fact.notes(), input.completionNotes())) {
					throw new AppException(HttpStatus.CONFLICT, "ALREADY_COMPLETED", "已有完成记录不会被覆盖；如需再次练习，请先重新开始任务。");
				}
			}
			return current;
		}
		if (current.status() == TaskStatus.CANCELLED && input.status() == TaskStatus.COMPLETED) {
			throw new AppException(HttpStatus.CONFLICT, "TASK_NOT_ACTIVE", "请先重新开始任务，再记录完成情况。");
		}
		var now = clock.instant();
		if (mapper.changeTaskStatus(owner, id, input, now) != 1) throw AppException.conflict();
		if (input.status() == TaskStatus.COMPLETED) mapper.insertCompletion(owner, id, current.version() + 1, input, now);
		if (input.status() == TaskStatus.CANCELLED) calendar.cancelTaskBooking(owner, id);
		return lockedTask(owner, id);
	}

	@Transactional(readOnly = true)
	public CompletionPage completions(UUID owner, UUID id, Long before, int limit) {
		task(owner, id);
		var rows = mapper.completions(owner, id, before, limit + 1);
		var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
		return new CompletionPage(items, rows.size() > limit ? items.getLast().taskVersion() : null);
	}

	private void checkApplication(UUID owner, UUID application) {
		if (application != null && applications.findOwned(owner, application) == null) throw AppException.notFound();
	}

	private Task lockedTask(UUID owner, UUID id) {
		var result = mapper.taskForUpdate(owner, id);
		if (result == null) throw AppException.notFound();
		return result;
	}

	private Created replay(UUID owner, String operation, UUID key, String hash) {
		var previous = idempotency.replay(owner, operation, key);
		if (previous == null) return null;
		if (!previous.requestHash().equals(hash)) {
			throw new AppException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "同一提交编号不能用于不同内容。");
		}
		return new Created(previous.resultId());
	}

	private static void checkVersion(long actual, long expected) {
		if (actual != expected) throw AppException.conflict();
	}

	private static AppException invalid(String code, String message) {
		return new AppException(HttpStatus.BAD_REQUEST, code, message);
	}
}
