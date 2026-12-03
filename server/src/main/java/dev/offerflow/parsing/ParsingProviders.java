package dev.offerflow.parsing;

import dev.offerflow.assets.AssetModels.Media;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.providers.*;

final class ParsingProviders implements ProviderAdapter {
	private final ProviderAdapter demo;
	private final OpenAiFileProvider openai;
	ParsingProviders(ProviderAdapter demo, OpenAiFileProvider openai) { this.demo = demo; this.openai = openai; }
	@Override public UsageModels.Quote quote(Media media) { return demo.quote(media); }
	@Override public ProviderResult parse(Media media, Scenario scenario, int attempt) { return demo.parse(media, scenario, attempt); }
	@Override public UsageModels.Quote quote(Media media, String version) {
		return OpenAiSettings.PARSE_VERSION.equals(version) ? openai.quote(media) : ProviderAdapter.super.quote(media, version);
	}
	@Override public ProviderResult parse(Source source, int attempt, ProviderCall call) {
		return OpenAiSettings.PARSE_VERSION.equals(source.row().processorVersion())
			? openai.parse(source, call) : ProviderAdapter.super.parse(source, attempt, call);
	}
}
