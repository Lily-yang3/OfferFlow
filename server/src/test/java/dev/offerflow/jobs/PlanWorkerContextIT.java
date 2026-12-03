package dev.offerflow.jobs;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.agents.AgentService;
import dev.offerflow.applications.*;
import dev.offerflow.assets.*;
import dev.offerflow.plans.*;
import static org.assertj.core.api.Assertions.*;

class PlanWorkerContextIT {
	@Test void theIndependentNonWebWorkerResolvesAndExecutesThePlanCleanupIntegration() throws Exception {
		var route = "t18-context-" + UUID.randomUUID();
		try (var context = new SpringApplicationBuilder(WorkerProcess.Configuration.class).web(WebApplicationType.NONE).profiles("integration")
				.run("--offerflow.assets.enabled=false", "--offerflow.agents.demo-enabled=true", "--offerflow.parsing.demo-enabled=true",
					"--offerflow.reminders.scheduling-enabled=false", "--spring.main.banner-mode=off",
					"--offerflow.rabbit.host=127.0.0.1", "--offerflow.rabbit.port=1",
					"--offerflow.rabbit.username=unused-fixture", "--offerflow.rabbit.password=unused-fixture",
					"--offerflow.rabbit.exchange=" + route, "--offerflow.rabbit.queue=" + route, "--offerflow.rabbit.routing-key=" + route)) {
			var db = context.getBean(JdbcTemplate.class);
			assertThat(db.queryForObject("SELECT DATABASE()", String.class)).matches("offerflow_upgrade_agent_core_[a-f0-9]{12}");
			assertThat(context.getBean(PlanMapper.class)).isNotNull();
			assertThat(context.getBean(RabbitJobRuntime.class)).isNotNull();
			assertThat(context.getBeansOfType(PlanService.class)).isEmpty();
			assertThat(context.getBeansOfType(OriginalStore.class)).isEmpty();
			assertThat(context.getBeansOfType(JobWorker.Handler.class)).containsKeys("reminder.prepare", "material.parse", AgentService.STEP);
			var owner = UUID.randomUUID();
			db.update("""
				INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at)
				VALUES (?,?,'unused-synthetic-hash','Synthetic worker','UTC',UTC_TIMESTAMP(6))
				""", owner.toString(), "worker-plan-" + owner);
			var applications = context.getBean(ApplicationService.class);
			var app = applications.create(owner, UUID.randomUUID(), new ApplicationModels.CreateApplication("Synthetic company", "Synthetic role",
				null, null, ApplicationModels.Stage.INTERVIEWING, "Synthetic JD", "Synthetic resume", null));
			var round = applications.addInterview(owner, app.id(),
				new ApplicationModels.InterviewInput("Synthetic round", ApplicationModels.InterviewStatus.COMPLETED, null, 0L));
			var assets = context.getBean(AssetService.class);
			var asset = assets.initialize(owner, UUID.randomUUID(), new AssetModels.Initialize(app.id(), round.id(), "synthetic.pdf",
				"application/pdf", AssetModels.Kind.PDF, 100));
			var deleting = assets.delete(owner, asset.id(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version()));
			assertThat(deleting.deleteRequestedAt()).isNotNull();
			var impact = context.getBean(PlanCleanup.class).impact(owner, asset.id());
			assertThat(impact.plans()).isZero();
			assertThat(impact.tombstoned()).isTrue();
			Files.writeString(Path.of(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")).resolve("plan-worker-context.json"),
				context.getBean(JsonMapper.class).writeValueAsString(Map.of("source", System.getenv("OFFERFLOW_AGENT_SOURCE"),
					"non_web_production_configuration", true, "cleanup_mapper_and_service_executed", true,
					"metadata_fixture_tombstone", deleting.id(), "rabbit_runtime_not_started", true, "original_storage_not_exercised", true)));
		}
	}
}
