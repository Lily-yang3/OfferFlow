package dev.offerflow.providers;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import dev.offerflow.assets.*;
import dev.offerflow.parsing.*;
import dev.offerflow.parsing.ParsingModels.*;
import static dev.offerflow.providers.OpenAiFixture.*;
import static dev.offerflow.providers.DmxApiClientTest.client;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DmxApiAudioProviderTest {
	@TempDir Path temp;

	@Test void audioUsesRawSyntheticAuthorizationAndExactOriginalBytesButNeverInventsUsageOrLocators() throws Exception {
		var bytes = SyntheticAssets.wav();
		var media = new AssetModels.Media(AssetModels.Format.WAV, SyntheticAssets.sha256(bytes), bytes.length, 1000L, null, null, null);
		try (var stub = new OpenAiFixture(); var client = client(stub.dmxSettings()); var spool = new AssetSpool(temp.toRealPath(), "worker")) {
			var originals = mock(OriginalInputs.class);
			var source = source(media, stub.dmxSettings().parseQuote(JSON, media));
			var file = spool.receive(new ByteArrayInputStream(bytes), bytes.length);
			when(originals.open(eq(source.row().ownerId()), eq(source.row().assetId()), eq(4L), eq(media), anyLong(), any())).thenReturn(file);
			stub.respond(request -> {
				assertThat(request.path()).isEqualTo("/v1/audio/transcriptions");
				assertThat(request.authorization()).isEqualTo("dmxapi-local-synthetic-fixture-only");
				var multipart = new String(request.body(), StandardCharsets.ISO_8859_1);
				assertThat(multipart).contains("name=\"model\"\r\n\r\nsynthetic-audio-model", "filename=\"source.wav\"");
				var marker = "Content-Type: audio/wav\r\n\r\n";
				var offset = multipart.indexOf(marker);
				assertThat(offset).isGreaterThanOrEqualTo(0);
				assertThat(Arrays.copyOfRange(request.body(), offset + marker.length(), offset + marker.length() + bytes.length)).isEqualTo(bytes);
				return Reply.json(Map.of("text", "Synthetic audio text", "usage", Map.of("type", "duration", "seconds", 1),
					"segments", List.of(Map.of("start", 0, "end", 1))));
			});
			var result = new DmxApiAudioProvider(stub.dmxSettings(), client, originals, JSON).parse(source, new ProviderCall(() -> {}));
			assertThat(result.units()).isNull();
			assertThat(TranscriptAssembler.unlocated(result)).singleElement().satisfies(segment -> {
				assertThat(segment.text()).isEqualTo("Synthetic audio text");
				assertThat(segment.startMillis()).isNull(); assertThat(segment.endMillis()).isNull(); assertThat(segment.page()).isNull();
			});
			assertThat(stub.requests()).hasSize(1);
			assertThat(Files.exists(file.path())).isFalse();
		}
	}

	@Test void unsupportedOriginalsAndChangedQuotesFailBeforeReadingAndMalformedAudioTextIsNotPublished() throws Exception {
		var bytes = SyntheticAssets.wav();
		var media = new AssetModels.Media(AssetModels.Format.WAV, SyntheticAssets.sha256(bytes), bytes.length, 1000L, null, null, null);
		try (var stub = new OpenAiFixture(); var client = client(stub.dmxSettings()); var spool = new AssetSpool(temp.toRealPath(), "worker")) {
			var originals = mock(OriginalInputs.class);
			var provider = new DmxApiAudioProvider(stub.dmxSettings(), client, originals, JSON);
			var pdf = new AssetModels.Media(AssetModels.Format.PDF, "a".repeat(64), 100, null, null, null, 1);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> provider.quote(pdf))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.UNSUPPORTED_MEDIA));
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
				provider.parse(source(media, stub.settings().parseQuote(JSON, media)), new ProviderCall(() -> {})));
			verifyNoInteractions(originals);
			assertThat(stub.requests()).isEmpty();
			when(originals.open(any(), any(), anyLong(), any(), anyLong(), any())).thenAnswer(call ->
				spool.receive(new ByteArrayInputStream(bytes), bytes.length));
			for (var invalid : List.of(Map.of("text", " ".repeat(2)), Map.of("text", "x".repeat(8001)),
					Map.of("text", "synthetic", "error", Map.of("message", "untrusted")), Map.of("text", 7))) {
				stub.respond(request -> Reply.json(invalid));
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
					provider.parse(source(media, provider.quote(media)), new ProviderCall(() -> {})))
					.satisfies(failure -> {
						assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INVALID_RESPONSE);
						assertThat(failure.chargedMicros()).isNull();
					});
			}
		}
	}

	private static Source source(AssetModels.Media media, UsageModels.Quote quote) {
		var id = UUID.randomUUID();
		var row = new Row(id, UUID.randomUUID(), UUID.randomUUID(), id, null, UUID.randomUUID(), 4, media.sha256(),
			JSON.writeValueAsString(media), Scenario.SUCCESS, DmxApiSettings.PARSE_VERSION, JSON.writeValueAsString(quote), null, Instant.now());
		return new Source(row, media, quote);
	}
}
