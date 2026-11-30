package dev.offerflow.learning;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.common.AppException;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.common.RequestHash;
import dev.offerflow.learning.LearningModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LearningServiceTest {
	@Mock LearningMapper mapper;
	@Mock ApplicationMapper applications;
	@Mock CalendarService calendar;
	@Mock IdempotencyMapper idempotency;
	final UUID owner = UUID.randomUUID(), id = UUID.randomUUID(), key = UUID.randomUUID();
	final Instant now = Instant.parse("2026-01-01T12:00:00Z");
	final JsonMapper json = new JsonMapper();
	LearningService service;

	@BeforeEach
	void setup() {
		service = new LearningService(mapper, applications, calendar, idempotency, Clock.fixed(now, ZoneOffset.UTC), json);
	}

	@Test
	void foreignQuestionSourceAndTaskSourceStopBeforeCreation() {
		var application = UUID.randomUUID();
		var question = new QuestionInput("Synthetic question", "", null, application, null);
		assertThatThrownBy(() -> service.createQuestion(owner, key, question))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("NOT_FOUND"));
		assertThatThrownBy(() -> service.createTask(owner, key, new TaskInput("Practice", null, null, id)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("NOT_FOUND"));
		verify(idempotency, never()).claim(any(), any(), any(), any(), any(), any());
	}

	@Test
	void answerAppendsExactlyTheReservedRevisionAndPreservesOriginalBytes() {
		var original = new Question(id, "Original question", "  Original wrong answer\n", "Source", null, null, 2, now, now);
		when(mapper.questionForUpdate(owner, id)).thenReturn(original);
		when(mapper.reserveAnswer(owner, id, 2, now)).thenReturn(1);
		var input = new AnswerInput(2L, "  Revised answer\n", "User note");
		var created = service.addAnswer(owner, id, key, input);
		var order = inOrder(calendar, mapper);
		order.verify(calendar).lockForRelatedWrite(owner);
		order.verify(mapper).questionForUpdate(owner, id);
		order.verify(mapper).reserveAnswer(owner, id, 2, now);
		order.verify(mapper).insertAnswer(owner, id, created.id(), 3, input, now);
		verify(mapper, never()).insertQuestion(any(), any(), any(), any());
		assertThat(original.originalAnswer()).isEqualTo("  Original wrong answer\n");
	}

	@Test
	void staleAnswerAndLosingCasCannotPublishARevisionOrIdempotencyClaim() {
		when(mapper.questionForUpdate(owner, id)).thenReturn(new Question(id, "Q", "", null, null, null, 2, now, now));
		assertThatThrownBy(() -> service.addAnswer(owner, id, key, new AnswerInput(1L, "A", null)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
		assertThatThrownBy(() -> service.addAnswer(owner, id, key, new AnswerInput(2L, "A", null)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
		verify(mapper, never()).insertAnswer(any(), any(), any(), anyLong(), any(), any());
		verify(idempotency, never()).claim(any(), any(), any(), any(), any(), any());
	}

	@Test
	void taskReplayPrecedesChangedSourceValidationButCannotChangePayload() {
		var input = new TaskInput("Practice", null, null, null);
		when(idempotency.replay(owner, "CREATE_LEARNING_TASK", key))
			.thenReturn(new IdempotencyMapper.Replay(RequestHash.of(json, input), id));
		assertThat(service.createTask(owner, key, input).id()).isEqualTo(id);
		assertThatThrownBy(() -> service.createTask(owner, key, new TaskInput("Changed", null, null, null)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_CONFLICT"));
		verifyNoInteractions(mapper, applications);
	}

	@Test
	void completingATaskAppendsOneFactAfterCasAndDoesNotInventMasteryOrCancelThePlan() {
		when(mapper.taskForUpdate(owner, id)).thenReturn(task(TaskStatus.IN_PROGRESS, 2), task(TaskStatus.COMPLETED, 3));
		var input = new ChangeTaskStatus(TaskStatus.COMPLETED, 2L, 35, "Practiced twice");
		when(mapper.changeTaskStatus(owner, id, input, now)).thenReturn(1);
		assertThat(service.changeStatus(owner, id, input).status()).isEqualTo(TaskStatus.COMPLETED);
		var order = inOrder(calendar, mapper);
		order.verify(calendar).lockForRelatedWrite(owner);
		order.verify(mapper).taskForUpdate(owner, id);
		order.verify(mapper).changeTaskStatus(owner, id, input, now);
		order.verify(mapper).insertCompletion(owner, id, 3, input, now);
		verify(calendar, never()).cancelTaskBooking(any(), any());
	}

	@Test
	void repeatedCompletionDoesNotDuplicateOrOverwriteAnExistingFact() {
		when(mapper.taskForUpdate(owner, id)).thenReturn(task(TaskStatus.COMPLETED, 3));
		when(mapper.latestCompletionForUpdate(owner, id)).thenReturn(new Completion(3, 35, "Practiced twice", now));
		service.changeStatus(owner, id, new ChangeTaskStatus(TaskStatus.COMPLETED, 3L, 35, "Practiced twice"));
		assertThatThrownBy(() -> service.changeStatus(owner, id, new ChangeTaskStatus(TaskStatus.COMPLETED, 3L, 50, "Changed")))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("ALREADY_COMPLETED"));
		verify(mapper, never()).changeTaskStatus(any(), any(), any(), any());
		verify(mapper, never()).insertCompletion(any(), any(), anyLong(), any(), any());
	}

	@Test
	void cancellationUsesTheSharedCalendarTransactionButReopeningKeepsHistoricalFacts() {
		when(mapper.taskForUpdate(owner, id)).thenReturn(task(TaskStatus.PENDING, 0), task(TaskStatus.CANCELLED, 1),
			task(TaskStatus.CANCELLED, 1), task(TaskStatus.IN_PROGRESS, 2));
		var cancel = new ChangeTaskStatus(TaskStatus.CANCELLED, 0L, null, null);
		var reopen = new ChangeTaskStatus(TaskStatus.IN_PROGRESS, 1L, null, null);
		when(mapper.changeTaskStatus(owner, id, cancel, now)).thenReturn(1);
		when(mapper.changeTaskStatus(owner, id, reopen, now)).thenReturn(1);
		service.changeStatus(owner, id, cancel);
		service.changeStatus(owner, id, reopen);
		verify(calendar).cancelTaskBooking(owner, id);
		verify(mapper, never()).insertCompletion(any(), any(), anyLong(), any(), any());
	}

	@Test
	void cancelledTasksAndNonCompletionActionsCannotInventCompletionFacts() {
		when(mapper.taskForUpdate(owner, id)).thenReturn(task(TaskStatus.CANCELLED, 0));
		assertThatThrownBy(() -> service.changeStatus(owner, id, new ChangeTaskStatus(TaskStatus.COMPLETED, 0L, null, null)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("TASK_NOT_ACTIVE"));
		assertThatThrownBy(() -> service.changeStatus(owner, id, new ChangeTaskStatus(TaskStatus.IN_PROGRESS, 0L, 20, null)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("INVALID_COMPLETION"));
		verify(mapper, never()).changeTaskStatus(any(), any(), any(), any());
	}

	private Task task(TaskStatus status, long version) {
		return new Task(id, "Practice", null, null, null, status, version, now, now, null, null, null, null, 0, null);
	}
}
