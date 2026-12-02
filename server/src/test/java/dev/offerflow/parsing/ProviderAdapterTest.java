package dev.offerflow.parsing;

import org.junit.jupiter.api.Test;
import dev.offerflow.assets.AssetModels.Format;
import dev.offerflow.assets.AssetModels.Kind;
import dev.offerflow.assets.AssetModels.Media;
import dev.offerflow.parsing.ParsingModels.*;
import static org.assertj.core.api.Assertions.*;

class ProviderAdapterTest {
	private final ProviderAdapter provider = new DemoProvider();

	@Test void everyDeclaredMediaKindUsesVerifiedDimensionsAndReturnsClearlySyntheticText() {
		for (var format : Format.values()) {
			var media = new Media(format, "a".repeat(64), 100, format.kind() == Kind.AUDIO ? 3_600_000L : null,
				format.kind() == Kind.IMAGE ? 24 : null, format.kind() == Kind.IMAGE ? 16 : null, format == Format.PDF ? 100 : null);
			var quote = provider.quote(media);
			var response = provider.parse(media, Scenario.SUCCESS, 1);
			assertThat(response.units()).isEqualTo(quote.maximumUnits());
			assertThat(TranscriptAssembler.assemble(media, response)).allSatisfy(segment -> assertThat(segment.text()).contains("模拟"));
			assertThat(quote.currency()).isEqualTo("DEMO_CREDIT");
		}
	}

	@Test void rateLimitAndTimeoutAreTypedFailuresWithoutAnInternalRetryOrSuccessFallback() {
		var media = pdf();
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> provider.parse(media, Scenario.RATE_LIMIT_ONCE, 1))
			.satisfies(failure -> assertThat(failure.problem()).isEqualTo(Problem.RATE_LIMITED));
		assertThat(TranscriptAssembler.assemble(media, provider.parse(media, Scenario.RATE_LIMIT_ONCE, 2))).hasSize(1);
		for (int attempt = 1; attempt <= 3; attempt++) {
			int current = attempt;
			assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> provider.parse(media, Scenario.TIMEOUT_UNKNOWN, current))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(Problem.TIMEOUT_UNKNOWN));
		}
	}

	@Test void invalidResponsesKeepKnownUsageButCannotBeNormalizedAsSuccess() {
		var response = provider.parse(pdf(), Scenario.INVALID_RESPONSE, 1);
		assertThat(response.units()).isEqualTo(1);
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(() -> TranscriptAssembler.assemble(pdf(), response))
			.satisfies(failure -> assertThat(failure.problem()).isEqualTo(Problem.INVALID_RESPONSE));
	}
	private static Media pdf() { return new Media(Format.PDF, "a".repeat(64), 100, null, null, null, 1); }
}
