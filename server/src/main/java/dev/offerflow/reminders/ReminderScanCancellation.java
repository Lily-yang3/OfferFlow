package dev.offerflow.reminders;

import java.sql.SQLException;
import java.sql.Statement;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.ResultHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Intercepts({
	@Signature(type = StatementHandler.class, method = "query", args = {Statement.class, ResultHandler.class}),
	@Signature(type = StatementHandler.class, method = "update", args = {Statement.class})
})
final class ReminderScanCancellation implements Interceptor {
	private static final Logger log = LoggerFactory.getLogger(ReminderScanCancellation.class);
	private static final ThreadLocal<Scope> current = new ThreadLocal<>();

	@Override public Object intercept(Invocation invocation) throws Throwable {
		var scope = current.get();
		return scope == null ? invocation.proceed() : scope.execute(invocation);
	}

	static final class Scope implements AutoCloseable {
		private volatile boolean requested;
		private Statement executing;

		Scope bind() {
			if (current.get() != null) throw new IllegalStateException("Reminder cancellation scope is already bound");
			current.set(this);
			return this;
		}

		private Object execute(Invocation invocation) throws Throwable {
			synchronized (this) {
				if (requested) throw new Stopped();
				if (executing != null) throw new IllegalStateException("Nested reminder SQL execution is not supported");
				executing = (Statement) invocation.getArgs()[0];
			}
			try {
				return invocation.proceed();
			} finally {
				synchronized (this) { executing = null; notifyAll(); }
			}
		}

		synchronized void cancel() {
			requested = true;
			while (executing != null) {
				try {
					executing.cancel();
				} catch (SQLException failure) {
					log.atError().addKeyValue("event", "reminder_query_cancel_failed")
						.addKeyValue("error_type", failure.getClass().getSimpleName()).addKeyValue("sql_state", failure.getSQLState())
						.log("The current scan query could not be cancelled; bounded scheduler teardown remains authoritative");
					return;
				}
				try {
					// Cancellation before JDBC begins executing is a no-op; retry until this exact statement hands off.
					wait(25);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					log.atWarn().addKeyValue("event", "reminder_query_cancel_interrupted")
						.log("Query cancellation wait was interrupted; outstanding work still requires recovery");
					return;
				}
			}
		}

		boolean causedByCancellation(RuntimeException failure) {
			if (!requested) return false;
			for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
				if (cause instanceof Stopped || (cause instanceof SQLException
						&& cause.getClass().getName().equals("com.mysql.cj.jdbc.exceptions.MySQLStatementCancelledException"))) return true;
			}
			return false;
		}

		@Override public void close() {
			if (current.get() != this) throw new IllegalStateException("Reminder cancellation scope belongs to another execution");
			current.remove();
		}
	}

	private static final class Stopped extends RuntimeException {
		Stopped() { super("Reminder scan is stopping before another SQL statement"); }
	}
}
