package dev.offerflow.plans;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.*;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.common.*;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.learning.LearningService;
import dev.offerflow.reminders.ReminderService;
import dev.offerflow.plans.PlanModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PlanSubmissionServiceTest {
	@Mock PlanMapper mapper;
	@Mock PlanService plans;
	@Mock PlanSources sources;
	@Mock CalendarService calendar;
	@Mock LearningService learning;
	@Mock ReminderService reminders;
	@Mock IdempotencyMapper idempotency;
	@Mock JobMapper jobs;
	final JsonMapper json = new JsonMapper();
	final UUID owner = UUID.randomUUID(), plan = UUID.randomUUID(), key = UUID.randomUUID(), input = UUID.randomUUID(), result = UUID.randomUUID();
	final Instant now = Instant.parse("2026-12-04T08:00:00Z");
	final Binding binding = new Binding(0L, input, "a".repeat(64), "b".repeat(64), 7L, "c".repeat(64));
	final Submit request = new Submit(UUID.randomUUID(), binding);
	final AtomicReference<String> requestHash = new AtomicReference<>();
	final AtomicReference<UUID> reservedId = new AtomicReference<>();
	PlanSubmissionService service;
	int active, committed, rolledBack;

	@BeforeEach void setup() {
		var transactions = new PlatformTransactionManager() {
			@Override public TransactionStatus getTransaction(TransactionDefinition definition) {
				assertThat(++active).as("Sequential transactions cannot nest pooled connections").isEqualTo(1);
				assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);
				return new SimpleTransactionStatus();
			}
			@Override public void commit(TransactionStatus status) { active--; committed++; }
			@Override public void rollback(TransactionStatus status) { active--; rolledBack++; }
		};
		service = new PlanSubmissionService(mapper, plans, sources, calendar, learning, reminders, idempotency, jobs, json, transactions);
		when(jobs.now()).thenReturn(now);
		doAnswer(call -> { requestHash.compareAndSet(null, call.getArgument(3)); reservedId.set(call.getArgument(4)); return null; })
			.when(idempotency).reserve(eq(owner), eq("SUBMIT_PLAN"), eq(key), anyString(), any(), any());
	}

	@Test void completedReplayReturnsOriginalResultWithoutConsultingChangedCalendarOrSources() {
		when(idempotency.replay(owner, "SUBMIT_PLAN", key)).thenAnswer(call -> new IdempotencyMapper.Replay(requestHash.get(), result));
		var original = new Result(List.of(new Resource(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), List.of(UUID.randomUUID()))), 8);
		when(mapper.submission(owner, result)).thenAnswer(call -> row(SubmissionState.COMPLETED, json.writeValueAsString(original)));
		var replay = service.submit(owner, plan, key, request);
		assertThat(replay.result()).isEqualTo(original);
		assertThat(replay.state()).isEqualTo(SubmissionState.COMPLETED);
		assertThat(committed).isEqualTo(1);
		assertThat(active).isZero();
		verifyNoInteractions(plans, sources, calendar, learning, reminders);
		verify(mapper, never()).insertSubmission(any());
	}

	@Test void sameKeyDifferentBodyCannotReplaceOrExecuteTheOriginalRequest() {
		when(idempotency.replay(owner, "SUBMIT_PLAN", key)).thenReturn(new IdempotencyMapper.Replay("d".repeat(64), result));
		assertCode(() -> service.submit(owner, plan, key, request), "IDEMPOTENCY_CONFLICT");
		assertThat(rolledBack).isEqualTo(1);
		verifyNoInteractions(mapper, plans, sources, calendar, learning, reminders);
	}

	@Test void processingReplayReturnsTheSameResultAddressWithoutWaitingForOrRepeatingTheWrites() {
		when(idempotency.replay(owner, "SUBMIT_PLAN", key)).thenAnswer(call -> new IdempotencyMapper.Replay(requestHash.get(), result));
		when(mapper.submission(owner, result)).thenAnswer(call -> row(SubmissionState.PROCESSING, null));
		var response = service.submit(owner, plan, key, request);
		assertThat(response.resultUrl()).isEqualTo("/api/plan-submissions/" + result);
		assertThat(response.state()).isEqualTo(SubmissionState.PROCESSING);
		assertThat(response.result()).isNull();
		verify(mapper, never()).lockSubmission(any(), any());
		verifyNoInteractions(plans, sources, calendar, learning, reminders);
	}

	@Test void aNewSubmissionWithChangedCalendarRollsBackExecutionAndPersistsAnExplicitRetryableAttemptFailure() {
		var admitted = new AtomicReference<Submission>();
		when(idempotency.replay(owner, "SUBMIT_PLAN", key)).thenAnswer(call -> new IdempotencyMapper.Replay(requestHash.get(), reservedId.get()));
		var confirmation = new Confirmation(request.confirmationId(), owner, plan, 0, input, binding.inputSha256(),
			binding.sourcesSha256(), 7, binding.actionsSha256(), now.plusSeconds(600), null, null, now.minusSeconds(60));
		when(mapper.confirmation(owner, plan, request.confirmationId())).thenReturn(confirmation);
		doAnswer(call -> { admitted.set(call.getArgument(0)); return null; }).when(mapper).insertSubmission(any());
		when(mapper.lockSubmission(eq(owner), any())).thenAnswer(call -> admitted.get());
		var row = new Row(plan, owner, UUID.randomUUID(), input, UUID.randomUUID(), 1, binding.inputSha256(), binding.sourcesSha256(),
			"{}", 7, binding.actionsSha256(), "{}", 0, State.DRAFT, null, now, now);
		when(mapper.row(owner, plan)).thenReturn(row);
		when(mapper.lock(owner, plan)).thenReturn(row);
		when(mapper.lockConfirmation(owner, plan, request.confirmationId())).thenReturn(confirmation);
		doThrow(ApprovalPolicy.conflict("CALENDAR_REVISION_CONFLICT")).when(plans).validateCurrent(eq(row), any());
		assertCode(() -> service.submit(owner, plan, key, request), "CALENDAR_REVISION_CONFLICT");
		verify(mapper).failSubmission(eq(admitted.get()), eq("CALENDAR_REVISION_CONFLICT"), eq(now));
		verify(mapper, never()).consume(any(), any(), any());
		verifyNoInteractions(calendar, learning, reminders);
		assertThat(committed).isEqualTo(2);
		assertThat(rolledBack).isEqualTo(1);
		assertThat(active).isZero();
	}

	private Submission row(SubmissionState state, String output) {
		return new Submission(result, owner, plan, request.confirmationId(), requestHash.get(), state, UUID.randomUUID(),
			now.plusSeconds(30), output, null, now, now);
	}
	private static void assertCode(Runnable operation, String code) {
		assertThatExceptionOfType(AppException.class).isThrownBy(operation::run).satisfies(error -> assertThat(error.code()).isEqualTo(code));
	}
}
