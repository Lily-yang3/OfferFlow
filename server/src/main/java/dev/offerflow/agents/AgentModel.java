package dev.offerflow.agents;

import dev.offerflow.agents.AgentModels.*;

/** Application port for the local deterministic simulation, not a Spring AI integration. */
public interface AgentModel {
	ModelResponse request(ModelContext context);
}
