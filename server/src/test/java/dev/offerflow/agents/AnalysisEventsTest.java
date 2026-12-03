package dev.offerflow.agents;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.transaction.support.*;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.*;
import dev.offerflow.agents.AnalysisEvents.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisEventsTest {
	final UUID owner = UUID.randomUUID(), run = UUID.randomUUID(), job = UUID.randomUUID(), input = UUID.randomUUID();
	final AnalysisEventMapper mapper = mock(AnalysisEventMapper.class);
	final AgentMapper agents = mock(AgentMapper.class);
	final AgentReadAccess access = mock(AgentReadAccess.class);
	final JobMapper jobs = mock(JobMapper.class);
	final AnalysisEvents events = new AnalysisEvents(mapper, agents, access, jobs);
	final Instant now = Instant.parse("2026-12-03T08:00:00Z");

	@BeforeEach void setup() {
		TransactionSynchronizationManager.setActualTransactionActive(true);
		TransactionSynchronizationManager.initSynchronization();
		var row = mock(AgentModels.Row.class);
		when(row.version()).thenReturn(7L); when(row.actionSequence()).thenReturn(3);
		when(agents.row(owner, run)).thenReturn(row);
		when(access.visible(row)).thenReturn(true);
		var execution = new AgentModels.Execution(UUID.randomUUID(), owner, run, input, 1, job, now);
		when(agents.current(owner, run)).thenReturn(execution); when(agents.byJob(owner, job)).thenReturn(execution);
		var inputRow = mock(AgentModels.InputRow.class); when(inputRow.revision()).thenReturn(1);
		when(agents.input(owner, input)).thenReturn(inputRow);
		var jobRow = mock(JobModels.JobRow.class); when(jobRow.version()).thenReturn(2L); when(jobRow.state()).thenReturn(JobModels.JobState.RUNNING);
		when(jobs.job(owner, job)).thenReturn(jobRow); when(jobs.now()).thenReturn(now);
		when(mapper.lock(owner, run)).thenReturn(10L); when(mapper.advance(eq(owner), eq(run), anyLong())).thenReturn(1);
		when(mapper.cursor(owner, run)).thenReturn(10L);
	}
	@AfterEach void cleanup() {
		for (var synchronization : TransactionSynchronizationManager.getSynchronizations()) synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
		TransactionSynchronizationManager.clearSynchronization();
		TransactionSynchronizationManager.setActualTransactionActive(false);
	}
	@ParameterizedTest @NullSource @ValueSource(strings = {"", "-1", "+1", "01", " 1", "1.0", "9223372036854775808", "1e2"})
	void rejectsMalformedAndOverflowingCursor(String value) {
		assertThatExceptionOfType(AppException.class).isThrownBy(() -> AnalysisEvents.position(value))
			.satisfies(error -> assertThat(error.code()).isEqualTo("INVALID_EVENT_CURSOR"));
	}
	@Test void stagesAreCapturedWhenTheyHappenButCursorWritesWaitForOuterCommit() {
		events.changed(owner, job, JobChangeListener.Change.STATE);
		when(agents.row(owner, run).version()).thenReturn(8L);
		events.record(owner, run, Phase.MODEL_STARTED);
		verify(mapper, never()).lock(any(), any()); verify(mapper, never()).insert(any(), any());
		assertThat(events.cursor(owner, run)).isEqualTo("10");
		TransactionSynchronizationManager.getSynchronizations().forEach(item -> item.beforeCommit(false));
		var ordered = inOrder(mapper);
		ordered.verify(mapper).lock(owner, run);
		ordered.verify(mapper).insert(owner, new Event(run, "11", Phase.JOB_RUNNING, 7, 2, 1, 1, 3, now));
		ordered.verify(mapper).insert(owner, new Event(run, "12", Phase.MODEL_STARTED, 8, 2, 1, 1, 3, now));
		ordered.verify(mapper).advance(owner, run, 12);
		ordered.verify(mapper).prune(owner, run, -116, now.minus(AnalysisEvents.RETENTION));
	}
	@Test void evenNewCursorInitializationWaitsForOuterCommitAndOnlyItsCommandHasAZeroWatermark() {
		when(mapper.cursor(owner, run)).thenReturn(null);
		when(mapper.lock(owner, run)).thenReturn(0L);
		assertThatIllegalStateException().isThrownBy(() -> events.cursor(owner, run));
		events.initialize(owner, run);
		events.record(owner, run, Phase.EXECUTION_QUEUED);
		assertThat(events.cursor(owner, run)).isEqualTo("0");
		verify(mapper, never()).initialize(any(), any()); verify(mapper, never()).lock(any(), any());
		TransactionSynchronizationManager.getSynchronizations().forEach(item -> item.beforeCommit(false));
		var ordered = inOrder(mapper);
		ordered.verify(mapper).initialize(owner, run);
		ordered.verify(mapper).lock(owner, run);
		ordered.verify(mapper).insert(owner, new Event(run, "1", Phase.EXECUTION_QUEUED, 7, 2, 1, 1, 3, now));
		ordered.verify(mapper).advance(owner, run, 1);
	}
	@Test void rollbackDoesNotWriteAndPurgeDiscardsPendingMetadataOnlyAtCommit() {
		events.record(owner, run, Phase.RUN_CHANGED);
		events.purge(owner, run);
		verifyNoInteractions(mapper);
		TransactionSynchronizationManager.getSynchronizations().forEach(item -> item.beforeCommit(false));
		var ordered = inOrder(mapper);
		ordered.verify(mapper).lock(owner, run); ordered.verify(mapper).purge(owner, run);
		verify(mapper, never()).insert(any(), any()); verify(mapper, never()).advance(any(), any(), anyLong());
	}
	@Test void absentOwnerIsRejectedBeforeCursorParsingAndGapsCannotBeSilentlySkipped() {
		assertThatExceptionOfType(AppException.class).isThrownBy(() -> events.read(UUID.randomUUID(), run, "not-a-cursor"))
			.satisfies(error -> assertThat(error.code()).isEqualTo("NOT_FOUND"));
		assertThatExceptionOfType(AppException.class).isThrownBy(() -> events.read(owner, run, "11"))
			.satisfies(error -> assertThat(error.code()).isEqualTo("EVENT_CURSOR_AHEAD"));
		when(mapper.after(eq(owner), eq(run), eq(7L), any(), eq(16))).thenReturn(List.of(
			new Event(run, "8", Phase.RUN_CHANGED, 7, 2, 1, 1, 3, now),
			new Event(run, "10", Phase.USAGE_CHANGED, 7, 2, 1, 1, 3, now)));
		assertThatExceptionOfType(AppException.class).isThrownBy(() -> events.read(owner, run, "7"))
			.satisfies(error -> assertThat(error.code()).isEqualTo("EVENT_HISTORY_GAP"));
	}
}
