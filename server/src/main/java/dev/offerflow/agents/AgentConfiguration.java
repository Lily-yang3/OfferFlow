package dev.offerflow.agents;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.UsageBudgetService;
import dev.offerflow.providers.OpenAiReview;
import dev.offerflow.providers.DmxApiReview;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AgentSettings.class)
public class AgentConfiguration {
	@Bean
	AgentModel demoAgentModel(JsonMapper json, OpenAiReview real, DmxApiReview dmx) { return new AgentProviders(new DemoAgentModel(json), real, dmx); }

	@Bean(AgentService.STEP)
	JobWorker.Handler reviewAgent(AgentService agents, AgentTools tools, AgentModel model, UsageBudgetService usage, JsonMapper json) {
		return new AgentHandler(agents, tools, model, usage, json);
	}

	@Bean
	JobPublicationGuard agentPublicationGuard(AgentService agents) { return agents::publication; }
}
