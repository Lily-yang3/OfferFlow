package dev.offerflow.parsing;

import dev.offerflow.assets.AssetModels.Media;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.providers.*;

final class ParsingProviders implements ProviderAdapter {
	private final ProviderAdapter demo;
	private final OpenAiFileProvider openai;
	private final DmxApiAudioProvider dmx;
	ParsingProviders(ProviderAdapter demo, OpenAiFileProvider openai, DmxApiAudioProvider dmx) {
		this.demo = demo; this.openai = openai; this.dmx = dmx;
	}
	@Override public UsageModels.Quote quote(Media media) { return demo.quote(media); }
	@Override public ProviderResult parse(Media media, Scenario scenario, int attempt) { return demo.parse(media, scenario, attempt); }
	@Override public UsageModels.Quote quote(Media media, String version) {
		return switch (ProviderChoice.parsing(version)) {
			case DEMO -> demo.quote(media);
			case OPENAI -> openai.quote(media);
			case DMXAPI -> dmx.quote(media);
		};
	}
	@Override public ProviderResult parse(Source source, int attempt, ProviderCall call) {
		return switch (ProviderChoice.parsing(source.row().processorVersion())) {
			case DEMO -> ProviderAdapter.super.parse(source, attempt, call);
			case OPENAI -> openai.parse(source, call);
			case DMXAPI -> dmx.parse(source, call);
		};
	}
}
