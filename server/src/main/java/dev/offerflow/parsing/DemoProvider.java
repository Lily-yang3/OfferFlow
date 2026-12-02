package dev.offerflow.parsing;

import java.util.List;
import java.util.stream.IntStream;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.parsing.ParsingModels.*;

/** Explicit synthetic responses only; this adapter never reads or recognizes the original bytes. */
public final class DemoProvider implements ProviderAdapter {
	public static final String VERSION = "demo-v1";

	@Override public UsageModels.Quote quote(AssetModels.Media media) {
		long units = switch (media.format().kind()) {
			case AUDIO -> Math.ceilDiv(media.durationMillis(), 60_000L);
			case PDF -> media.pages();
			case IMAGE -> 1;
		};
		return new UsageModels.Quote(UsageBudgetRules.CURRENCY, UsageBudgetRules.PRICE_VERSION, UsageBudgetRules.UNIT_PRICE, units);
	}

	@Override public ProviderResult parse(AssetModels.Media media, Scenario scenario, int attempt) {
		if (scenario == Scenario.RATE_LIMIT_ONCE && attempt == 1) throw new ParsingFailure(Problem.RATE_LIMITED);
		if (scenario == Scenario.TIMEOUT_UNKNOWN) throw new ParsingFailure(Problem.TIMEOUT_UNKNOWN);
		var units = quote(media).maximumUnits();
		if (scenario == Scenario.INVALID_RESPONSE) return new ProviderResult(units, null, null);
		return switch (media.format().kind()) {
			case AUDIO -> new ProviderResult(units, TranscriptAssembler.windows(media.durationMillis()).stream()
				.map(window -> new AudioChunk(window.index(), List.of(new Utterance(0, Math.min(3000, window.durationMillis()),
					"模拟片段 " + (window.index() + 1) + "：这里展示解析结果结构，不是录音中的原话。", false)))).toList(), List.of());
			case IMAGE -> new ProviderResult(units, List.of(),
				List.of(new Fragment(null, "模拟图片文字：未读取图中文字，也没有推测图片区域。", false)));
			case PDF -> new ProviderResult(units, List.of(), IntStream.rangeClosed(1, media.pages())
				.mapToObj(page -> new Fragment(page, "模拟第 " + page + " 页文字：这是固定样例，不是 PDF 原文。", false)).toList());
		};
	}
}
