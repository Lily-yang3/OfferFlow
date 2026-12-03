package dev.offerflow.parsing;

import dev.offerflow.assets.AssetModels.Media;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.providers.ProviderCall;

public interface ProviderAdapter {
	UsageModels.Quote quote(Media media);
	ProviderResult parse(Media media, Scenario scenario, int attempt);
	default UsageModels.Quote quote(Media media, String version) {
		if (!DemoProvider.VERSION.equals(version)) throw new IllegalArgumentException("Unsupported parsing provider");
		return quote(media);
	}
	default ProviderResult parse(Source source, int attempt, ProviderCall call) {
		if (!DemoProvider.VERSION.equals(source.row().processorVersion())) throw new IllegalArgumentException("Unsupported parsing provider");
		return parse(source.media(), source.row().scenario(), attempt);
	}
}
