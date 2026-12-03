package dev.offerflow.agents;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.UsageBudgetService;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AgentSettings.class)
public class AgentConfiguration {
	@Bean
	AgentModel demoAgentModel(JsonMapper json) { return new DemoAgentModel(json); }

	@Bean(AgentService.STEP)
	@ConditionalOnProperty(name = "offerflow.agents.demo-enabled", havingValue = "true")
	JobWorker.Handler reviewAgent(AgentService agents, AgentTools tools, AgentModel model, UsageBudgetService usage, JsonMapper json) {
		return new AgentHandler(agents, tools, model, usage, json);
	}

	@Bean
	JobPublicationGuard agentPublicationGuard(AgentService agents) { return agents::publication; }
}
