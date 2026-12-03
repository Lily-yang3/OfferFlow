package dev.offerflow.agents;

import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.providers.ProviderCall;

public interface AgentModel {
	ModelResponse request(ModelContext context);
	default ModelResponse request(ModelContext context, ProviderCall call) { return request(context); }
}
