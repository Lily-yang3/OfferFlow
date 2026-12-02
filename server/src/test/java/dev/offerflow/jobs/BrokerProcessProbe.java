package dev.offerflow.jobs;

import java.io.IOException;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import dev.offerflow.jobs.JobModels.Failure;
import dev.offerflow.jobs.JobModels.Lease;

/** Synthetic processors only; the context, consumer, publisher and recovery loop are production implementations. */
public final class BrokerProcessProbe {
	private BrokerProcessProbe() {}
	private static String mode = "normal";

	@TestConfiguration(proxyBeanMethods = false)
	static class Handlers {
		@Bean JobWorker.Handler probe() { return lease -> "{\"worker_pid\":" + ProcessHandle.current().pid() + "}"; }
		@Bean JobWorker.Handler first() { return lease -> "{\"stage\":\"first\"}"; }
		@Bean JobWorker.Handler second() {
			return lease -> {
				if (mode.equals("pause-second")) pause();
				if (lease.checkpoints().size() != 1 || !lease.checkpoints().getFirst().resultJson().equals("{\"stage\":\"first\"}")) {
					throw new IllegalStateException("Missing committed checkpoint");
				}
				return "{\"stage\":\"second\",\"prior_result\":\"" + lease.checkpoints().getFirst().resultId() + "\"}";
			};
		}
		@Bean JobWorker.Handler transientFailure() { return lease -> { throw new JobWorker.WorkFailure(Failure.TRANSIENT_FAILURE); }; }
		@Bean JobWorker.Handler crashOnce() {
			return lease -> {
				if (lease.event().attempt() == 1) Runtime.getRuntime().halt(86);
				return "{\"recovered\":true}";
			};
		}
	}

	static ConfigurableApplicationContext context(String[] args) {
		var application = new SpringApplication(WorkerProcess.Configuration.class, Handlers.class);
		application.setWebApplicationType(WebApplicationType.NONE);
		application.setAdditionalProfiles("integration");
		application.setBannerMode(Banner.Mode.OFF);
		application.setLogStartupInfo(false);
		var context = application.run(args);
		var database = context.getBean(JdbcTemplate.class).queryForObject("SELECT DATABASE()", String.class);
		if (database == null || !database.matches("offerflow_jobs_test_[a-z0-9_]{1,32}")) {
			context.close();
			throw new IllegalStateException("Broker probes require a separately created offerflow_jobs_test_* database");
		}
		return context;
	}

	public static void main(String[] args) {
		if (args.length != 4 || !java.util.Set.of("normal", "pause-second").contains(args[0])) {
			throw new IllegalArgumentException("Expected explicit synthetic probe mode and three isolated routing arguments");
		}
		mode = args[0];
		try (var context = context(java.util.Arrays.copyOfRange(args, 1, args.length))) {
			context.getBean(RabbitJobRuntime.class).run();
		}
	}

	private static void pause() {
		try {
			if (System.in.read() != 'x') throw new IllegalStateException("Test checkpoint pause was not released");
		} catch (IOException failure) {
			throw new IllegalStateException("Test checkpoint pause failed", failure);
		}
	}
}
