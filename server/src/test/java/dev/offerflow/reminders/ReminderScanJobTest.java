package dev.offerflow.reminders;

import org.junit.jupiter.api.Test;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.apache.ibatis.executor.statement.StatementHandler;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import com.mysql.cj.jdbc.exceptions.MySQLStatementCancelledException;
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

	@Test void aStopBeforeSqlRegistrationRejectsOnlyScopedWorkAndLeavesTheNextBorrowerAlone() throws Exception {
		var statement = mock(Statement.class);
		var handler = mock(StatementHandler.class);
		var intercepted = (StatementHandler) new ReminderScanCancellation().plugin(handler);
		var scope = new ReminderScanCancellation.Scope();
		scope.cancel();
		try (var bound = scope.bind()) {
			assertThatThrownBy(() -> intercepted.query(statement, null)).hasMessageContaining("stopping");
		}
		verifyNoInteractions(handler, statement);
		intercepted.query(statement, null);
		verify(handler).query(statement, null);
		verifyNoInteractions(statement);
	}

	@Test void shutdownCancelsRegisteredSqlEvenIfTheDriverHasNotStartedWhenTheFirstCancelArrives() throws Exception {
		var maintenance = mock(ReminderMaintenance.class);
		var statement = mock(Statement.class);
		var handler = mock(StatementHandler.class);
		var intercepted = (StatementHandler) new ReminderScanCancellation().plugin(handler);
		var registered = new CountDownLatch(1);
		var firstCancel = new CountDownLatch(1);
		var beginDriver = new CountDownLatch(1);
		var driverCancelled = new CountDownLatch(1);
		var driverRunning = new AtomicBoolean();
		doAnswer(call -> {
			firstCancel.countDown();
			if (driverRunning.get()) driverCancelled.countDown();
			return null;
		}).when(statement).cancel();
		when(handler.query(statement, null)).thenAnswer(call -> {
			registered.countDown();
			boolean interrupted = false;
			try {
				while (true) {
					try { assertThat(beginDriver.await(5, TimeUnit.SECONDS)).isTrue(); break; }
					catch (InterruptedException stopping) { interrupted = true; }
				}
				driverRunning.set(true);
				assertThat(driverCancelled.await(5, TimeUnit.SECONDS)).isTrue();
				throw new MySQLStatementCancelledException();
			} finally { if (interrupted) Thread.currentThread().interrupt(); }
		});
		when(maintenance.scan()).thenAnswer(call -> {
			try { intercepted.query(statement, null); }
			catch (SQLException failure) { throw new IllegalStateException(failure); }
			return 0;
		});
		var job = new ReminderScanJob(maintenance);
		try (var threads = Executors.newFixedThreadPool(2)) {
			try {
				var scan = threads.submit(() -> {
					job.execute(mock(JobExecutionContext.class));
					boolean interrupted = Thread.currentThread().isInterrupted();
					doReturn(List.of()).when(handler).query(statement, null);
					assertThat(intercepted.query(statement, null)).isEmpty();
					return interrupted;
				});
				assertThat(registered.await(5, TimeUnit.SECONDS)).isTrue();
				var stopping = threads.submit(job::interrupt);
				assertThat(firstCancel.await(1, TimeUnit.SECONDS)).isTrue();
				beginDriver.countDown();
				assertThat(scan.get(2, TimeUnit.SECONDS)).isFalse();
				stopping.get(2, TimeUnit.SECONDS);
				verify(statement, atLeast(2)).cancel();
			} finally {
				beginDriver.countDown();
				driverCancelled.countDown();
			}
		}
	}

	@Test void anUnrelatedSqlTimeoutDuringStoppingIsStillReportedAsAFailure() {
		var maintenance = mock(ReminderMaintenance.class);
		var job = new ReminderScanJob(maintenance);
		when(maintenance.scan()).thenAnswer(call -> {
			job.interrupt();
			throw new org.springframework.dao.QueryTimeoutException("Synthetic query timeout");
		});
		assertThatExceptionOfType(JobExecutionException.class).isThrownBy(() -> job.execute(mock(JobExecutionContext.class)));
		assertThat(Thread.currentThread().isInterrupted()).isFalse();
	}
}
