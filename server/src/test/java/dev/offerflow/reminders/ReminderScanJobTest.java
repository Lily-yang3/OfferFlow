package dev.offerflow.reminders;

import org.junit.jupiter.api.Test;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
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
}
