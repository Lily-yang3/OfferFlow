package dev.offerflow.jobs;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import tools.jackson.databind.json.JsonMapper;

public final class WorkerProcess {
	private WorkerProcess() {}

	@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
	@ConditionalOnNotWebApplication
	@EnableAutoConfiguration
	@MapperScan(basePackages = {"dev.offerflow.jobs", "dev.offerflow.common", "dev.offerflow.assets",
		"dev.offerflow.calendar", "dev.offerflow.applications", "dev.offerflow.reminders", "dev.offerflow.parsing",
		"dev.offerflow.evidence", "dev.offerflow.learning", "dev.offerflow.agents", "dev.offerflow.plans"}, annotationClass = Mapper.class)
	@Import({JobService.class, OutboxService.class, dev.offerflow.assets.AssetService.class, dev.offerflow.assets.AssetConfiguration.class,
		dev.offerflow.common.CoreConfiguration.class, dev.offerflow.calendar.CalendarService.class,
		dev.offerflow.reminders.ReminderSchedule.class, dev.offerflow.reminders.ReminderService.class,
		dev.offerflow.reminders.ReminderConfiguration.class, dev.offerflow.reminders.ReminderMaintenance.class,
		dev.offerflow.parsing.ParsingConfiguration.class, dev.offerflow.parsing.ParsingService.class, dev.offerflow.parsing.UsageBudgetService.class,
		dev.offerflow.parsing.LocalUsageProcess.class,
		dev.offerflow.providers.OpenAiConfiguration.class, dev.offerflow.providers.OriginalInputs.class,
		dev.offerflow.providers.OpenAiFileProvider.class, dev.offerflow.providers.OpenAiReview.class,
		dev.offerflow.providers.DmxApiConfiguration.class, dev.offerflow.providers.DmxApiAudioProvider.class,
		dev.offerflow.providers.DmxApiReview.class, dev.offerflow.providers.LocalAsrProvider.class,
		dev.offerflow.evidence.EvidenceService.class, dev.offerflow.applications.ApplicationService.class,
		dev.offerflow.learning.LearningService.class, dev.offerflow.agents.AgentConfiguration.class,
		dev.offerflow.agents.AgentService.class, dev.offerflow.agents.AgentSources.class, dev.offerflow.agents.AgentTools.class,
		dev.offerflow.agents.AgentCleanup.class, dev.offerflow.plans.PlanCleanup.class,
		dev.offerflow.agents.AgentReadAccess.class, dev.offerflow.agents.AnalysisEvents.class,
		dev.offerflow.recovery.RecoveryJournal.class, dev.offerflow.recovery.RecoveryAdmin.class,
		dev.offerflow.recovery.RecoveryReplay.class, dev.offerflow.recovery.RecoveryObjects.class, RuntimeConfiguration.class})
	public static class Configuration {
		@Bean
		UserDetailsService noInteractiveAuthentication() {
			return username -> { throw new UsernameNotFoundException("Worker has no interactive authentication"); };
		}
	}

	@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
	@ConditionalOnNotWebApplication
	@ConditionalOnProperty(name = "offerflow.recovery.command", havingValue = "false", matchIfMissing = true)
	@EnableConfigurationProperties(RabbitSettings.class)
	static class RuntimeConfiguration {
		@Bean
		RabbitJobRuntime jobRuntime(RabbitSettings settings, JobService jobs, OutboxService outbox,
				ListableBeanFactory beans, JsonMapper json, dev.offerflow.recovery.RecoveryJournal journal) {
			return new RabbitJobRuntime(settings, jobs, outbox, beans.getBeansOfType(JobWorker.Handler.class), json, journal::assertReady);
		}
	}

	public static void run(String[] arguments) {
		var application = new SpringApplication(Configuration.class);
		application.setWebApplicationType(WebApplicationType.NONE);
		application.setBannerMode(Banner.Mode.OFF);
		try (var context = application.run(arguments)) {
			context.getBean(dev.offerflow.recovery.RecoveryJournal.class).assertReady();
			context.getBeanProvider(dev.offerflow.reminders.ReminderScheduler.class).ifAvailable(dev.offerflow.reminders.ReminderScheduler::start);
			context.getBean(RabbitJobRuntime.class).run();
		}
	}
}
