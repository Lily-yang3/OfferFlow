package dev.offerflow.agents;

import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.providers.*;

final class AgentProviders implements AgentModel {
	private final AgentModel demo;
	private final OpenAiReview real;
	AgentProviders(AgentModel demo, OpenAiReview real) { this.demo = demo; this.real = real; }
	@Override public ModelResponse request(ModelContext context) {
		if (!AgentRules.VERSION.equals(context.run().modelVersion())) throw new IllegalArgumentException("A provider call fence is required");
		return demo.request(context);
	}
	@Override public ModelResponse request(ModelContext context, ProviderCall call) {
		return OpenAiSettings.REVIEW_VERSION.equals(context.run().modelVersion()) ? real.request(context, call) : request(context);
	}
}
