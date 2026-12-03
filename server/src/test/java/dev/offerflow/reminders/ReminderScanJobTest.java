package dev.offerflow.reminders;

import org.junit.jupiter.api.Test;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReminderScanJobTest {
	@Test void oneScheduledInvocationRunsOneBoundedBusinessScan() throws Exception {
		var maintenance = mock(ReminderMaintenance.class);
		var context = mock(JobExecutionContext.class);
		when(maintenance.scan()).thenReturn(3);
		new ReminderScanJob(maintenance).execute(context);
		verify(maintenance).scan();
		verifyNoMoreInteractions(maintenance);
	}

	@Test void failureDoesNotRefireImmediatelyUnscheduleOrExposeThePrivateCause() {
		var maintenance = mock(ReminderMaintenance.class);
		when(maintenance.scan()).thenThrow(new IllegalStateException("Synthetic private fixture detail"));
		assertThatExceptionOfType(JobExecutionException.class).isThrownBy(() ->
			new ReminderScanJob(maintenance).execute(mock(JobExecutionContext.class)))
			.satisfies(failure -> {
				assertThat(failure.refireImmediately()).isFalse();
				assertThat(failure.unscheduleAllTriggers()).isFalse();
				assertThat(failure.unscheduleFiringTrigger()).isFalse();
				assertThat(failure.getCause()).isNull();
				assertThat(failure.getMessage()).doesNotContain("private fixture");
			});
		verify(maintenance).scan();
	}

	@Test void shutdownInterruptReachesTheCurrentScanWithoutLaunchingAnotherBatch() throws Exception {
		var maintenance = mock(ReminderMaintenance.class);
		var started = new CountDownLatch(1);
		var interrupted = new CountDownLatch(1);
		when(maintenance.scan()).thenAnswer(call -> {
			started.countDown();
			try { new CountDownLatch(1).await(5, TimeUnit.SECONDS); }
			catch (InterruptedException stopping) { Thread.currentThread().interrupt(); interrupted.countDown(); }
			return 0;
		});
		var job = new ReminderScanJob(maintenance);
		try (var thread = Executors.newSingleThreadExecutor()) {
			var result = thread.submit(() -> {
				job.execute(mock(JobExecutionContext.class));
				return Thread.currentThread().isInterrupted();
			});
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			job.interrupt();
			assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
			assertThat(result.get(1, TimeUnit.SECONDS)).isFalse();
		}
		verify(maintenance).scan();
	}

	@Test void anInterruptBeforeExecutionCannotBeLostAndStartAnotherBatch() throws Exception {
		var maintenance = mock(ReminderMaintenance.class);
		var job = new ReminderScanJob(maintenance);
		job.interrupt();
		job.execute(mock(JobExecutionContext.class));
		verifyNoInteractions(maintenance);
		assertThat(Thread.currentThread().isInterrupted()).isFalse();
	}

	@Test void aJobCreatedBeforeClosingCannotStartAfterTheSchedulerBeginsStopping() throws Exception {
		var maintenance = mock(ReminderMaintenance.class);
		var stopping = new AtomicBoolean();
		var job = new ReminderScanJob(maintenance, stopping::get);
		stopping.set(true);
		job.execute(mock(JobExecutionContext.class));
		verifyNoInteractions(maintenance);
		assertThat(Thread.currentThread().isInterrupted()).isFalse();
	}

	@Test void aStopRequestBeforeExecutionDoesNotConsumeAnUnownedThreadInterrupt() throws Exception {
		var maintenance = mock(ReminderMaintenance.class);
		var job = new ReminderScanJob(maintenance);
		job.interrupt();
		try (var thread = Executors.newSingleThreadExecutor()) {
			var result = thread.submit(() -> {
				Thread.currentThread().interrupt();
				try {
					job.execute(mock(JobExecutionContext.class));
					return Thread.currentThread().isInterrupted();
				} finally { Thread.interrupted(); }
			});
			assertThat(result.get(1, TimeUnit.SECONDS)).isTrue();
		}
		verifyNoInteractions(maintenance);
	}
}
