package dev.offerflow.providers;

import java.util.List;
import java.util.Objects;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.template.NoOpTemplateRenderer;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.providers.ProviderFailure.Problem;

final class DmxApiChatModel implements ChatModel {
	private static final String RECEIPT = "offerflow.dmxapi.charge";
	private record Charge(Long micros) {}
	private final DmxApiClient client;
	private final JsonMapper json;
	private final ProviderCall call;

	private DmxApiChatModel(DmxApiClient client, JsonMapper json, ProviderCall call) {
		this.client = Objects.requireNonNull(client);
		this.json = Objects.requireNonNull(json);
		this.call = Objects.requireNonNull(call);
	}

	static ChatClient create(DmxApiClient client, JsonMapper json, ProviderCall call) {
		// The durable AgentHandler owns tools, history and retries, not the framework advisor.
		var tools = ToolCallingAdvisor.builder().toolExecutionEligibilityChecker(response -> false)
			.disableInternalConversationHistory();
		return ChatClient.builder(new DmxApiChatModel(client, json, call), ObservationRegistry.NOOP, null, null, tools)
			.defaultTemplateRenderer(new NoOpTemplateRenderer()).build();
	}

	@Override public ChatResponse call(Prompt prompt) {
		var messages = prompt.getInstructions();
		if (messages.size() != 2 || !(messages.get(0) instanceof SystemMessage system)
				|| !(messages.get(1) instanceof UserMessage user) || !user.getMedia().isEmpty()
				|| system.getText() == null || system.getText().isBlank() || user.getText() == null || user.getText().isBlank()) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, 0L);
		}
		requireFixedOptions(prompt.getOptions());
		var request = json.createObjectNode();
		var body = request.putArray("messages");
		body.addObject().put("role", "system").put("content", system.getText());
		body.addObject().put("role", "user").put("content", user.getText());
		var response = client.chat(request, call);
		var charged = client.responseMicros(response);
		var text = client.outputText(response, charged);
		var metadata = ChatResponseMetadata.builder().id(response.path("id").asString())
			.model(response.path("model").asString()).keyValue(RECEIPT, new Charge(charged)).build();
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text),
			ChatGenerationMetadata.builder().finishReason("stop").build())), metadata);
	}

	static Long chargedMicros(ChatResponse response) {
		if (response == null || response.getResults().size() != 1
				|| !(response.getMetadata().get(RECEIPT) instanceof Charge charge)) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE);
		}
		// Framework token defaults cannot turn an unknown provider charge into zero.
		return charge.micros();
	}

	private static void requireFixedOptions(ChatOptions options) {
		if (options != null && (options.getModel() != null || options.getMaxTokens() != null
				|| options.getFrequencyPenalty() != null || options.getPresencePenalty() != null
				|| options.getTemperature() != null || options.getTopK() != null || options.getTopP() != null
				|| options.getStopSequences() != null && !options.getStopSequences().isEmpty()
				|| options instanceof ToolCallingChatOptions tools
					&& (!tools.getToolCallbacks().isEmpty() || !tools.getToolContext().isEmpty()))) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, 0L);
		}
	}
}
