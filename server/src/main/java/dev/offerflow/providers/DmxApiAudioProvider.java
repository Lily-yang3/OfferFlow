package dev.offerflow.providers;

import java.io.IOException;
import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.parsing.UsageModels;
import dev.offerflow.providers.ProviderFailure.Problem;

@Component
public final class DmxApiAudioProvider {
	private final DmxApiSettings settings;
	private final DmxApiClient client;
	private final OriginalInputs originals;
	private final JsonMapper json;
	public DmxApiAudioProvider(DmxApiSettings settings, DmxApiClient client, OriginalInputs originals, JsonMapper json) {
		this.settings = settings; this.client = client; this.originals = originals; this.json = json;
	}
	public UsageModels.Quote quote(AssetModels.Media media) { return settings.parseQuote(json, media); }

	public ProviderResult parse(Source source, ProviderCall call) {
		if (!DmxApiSettings.PARSE_VERSION.equals(source.row().processorVersion()) || source.row().scenario() != Scenario.SUCCESS
				|| !source.quote().equals(quote(source.media()))) throw new ProviderFailure(Problem.DISABLED, 0L);
		try (var file = originals.open(source.row().ownerId(), source.row().assetId(), source.row().sourceVersion(),
				source.media(), OpenAiSettings.MAX_AUDIO_BYTES, call)) {
			var response = client.transcribe(file.path(), source.media(), call);
			if (!response.path("text").isTextual() || !response.path("error").isMissingNode() && !response.path("error").isNull()) {
				throw new ProviderFailure(Problem.INVALID_RESPONSE);
			}
			var text = response.path("text").asString();
			if (text.length() > 8000 || !text.isEmpty() && text.isBlank()) throw new ProviderFailure(Problem.INVALID_RESPONSE);
			// A text-only STT example establishes no billable duration or token contract.
			return new ProviderResult(null, List.of(), List.of(new Fragment(null, text, text.isEmpty())));
		} catch (IOException unavailable) { throw new ProviderFailure(Problem.SOURCE_UNAVAILABLE); }
	}
}
