package dev.offerflow.jobs;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobModels.*;

/** Test-only process entry: explicit synthetic handlers, no HTTP listener and no broker transport. */
public final class WorkerProcessProbe {
	private WorkerProcessProbe() {}

	@TestConfiguration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	@MapperScan(basePackages = {"dev.offerflow.jobs", "dev.offerflow.common"}, annotationClass = Mapper.class)
	@Import({JobService.class, OutboxService.class})
	static class Configuration {
		@Bean
		UserDetailsService noInteractiveAuthentication() {
			return username -> { throw new UsernameNotFoundException("Test worker has no interactive authentication"); };
		}
	}

	static ConfigurableApplicationContext context() {
		var application = new SpringApplication(Configuration.class);
		application.setWebApplicationType(WebApplicationType.NONE);
		application.setAdditionalProfiles("integration");
		application.setBannerMode(Banner.Mode.OFF);
		application.setLogStartupInfo(false);
		application.setRegisterShutdownHook(false);
		var context = application.run();
		if (!"offerflow_test".equals(context.getBean(JdbcTemplate.class).queryForObject("SELECT DATABASE()", String.class))) {
			context.close();
			throw new IllegalStateException("Worker probe requires the isolated test database");
		}
		return context;
	}

	public static void main(String[] arguments) {
		if (arguments.length != 2 || !java.util.Set.of("run", "halt-after-claim", "hold").contains(arguments[0])) {
			throw new IllegalArgumentException("Expected a test mode and persisted event identifier");
		}
		try (var context = context()) {
			var mapper = context.getBean(JobMapper.class);
			var jobs = context.getBean(JobService.class);
			var event = mapper.envelope(UUID.fromString(arguments[1]));
			if (event == null) throw new IllegalStateException("Missing persisted test event");
			var worker = UUID.randomUUID();
			if (arguments[0].equals("halt-after-claim")) {
				if (jobs.claim(event, worker).status() != ClaimStatus.ACQUIRED) throw new IllegalStateException("Test lease was not acquired");
				System.out.println("TEST_WORKER_CLAIM_COMMITTED pid=" + ProcessHandle.current().pid());
				System.out.flush();
				Runtime.getRuntime().halt(86);
			}
			var handlers = Map.<String, JobWorker.Handler>of(
				"probe", lease -> "{\"ok\":true}",
				"first", lease -> "{\"stage\":\"first\"}",
				"second", lease -> {
					if (lease.checkpoints().size() != 1 || !lease.checkpoints().getFirst().name().equals("first")
							|| !lease.checkpoints().getFirst().resultJson().equals("{\"stage\":\"first\"}")) {
						throw new IllegalStateException("A fresh worker must read the committed predecessor from the database");
					}
					return "{\"stage\":\"second\",\"prior_result\":\"" + lease.checkpoints().getFirst().resultId() + "\"}";
				},
				"hold", lease -> {
					try {
						System.out.println("TEST_WORKER_HANDLER_WAITING pid=" + ProcessHandle.current().pid());
						if (System.in.read() != 'x') throw new IllegalStateException("Expected the test release signal");
					} catch (IOException failure) {
						throw new IllegalStateException("Test release channel failed", failure);
					}
					return "{\"heartbeat_observed\":true}";
				});
			var receipt = new JobWorker(jobs, handlers, worker, context.getBean(JsonMapper.class)).process(event);
			if (receipt.persistence() != FinishStatus.COMMITTED || receipt.failure() != null) {
				throw new IllegalStateException("Test worker did not commit its stage");
			}
			System.out.println("TEST_WORKER_STAGE_COMMITTED pid=" + ProcessHandle.current().pid());
		}
	}
}
