package dev.offerflow.agents;

import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.providers.*;

final class AgentProviders implements AgentModel {
	private final AgentModel demo;
	private final OpenAiReview real;
	private final DmxApiReview dmx;
	AgentProviders(AgentModel demo, OpenAiReview real, DmxApiReview dmx) { this.demo = demo; this.real = real; this.dmx = dmx; }
	@Override public ModelResponse request(ModelContext context) {
		if (!AgentRules.VERSION.equals(context.run().modelVersion())) throw new IllegalArgumentException("A provider call fence is required");
		return demo.request(context);
	}
	@Override public ModelResponse request(ModelContext context, ProviderCall call) {
		return switch (ProviderChoice.review(context.run().modelVersion())) {
			case DEMO -> request(context);
			case OPENAI -> real.request(context, call);
			case DMXAPI -> dmx.request(context, call);
			case LOCAL_ASR -> throw new IllegalStateException("Local speech recognition cannot run a review model");
		};
	}
}
