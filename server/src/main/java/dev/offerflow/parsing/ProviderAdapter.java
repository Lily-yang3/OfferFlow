package dev.offerflow.parsing;

import dev.offerflow.assets.AssetModels.Media;
import dev.offerflow.parsing.ParsingModels.*;

public interface ProviderAdapter {
	UsageModels.Quote quote(Media media);
	ProviderResult parse(Media media, Scenario scenario, int attempt);
}
