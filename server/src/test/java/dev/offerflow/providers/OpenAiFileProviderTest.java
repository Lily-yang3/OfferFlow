package dev.offerflow.providers;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import dev.offerflow.assets.*;
import dev.offerflow.parsing.*;
import dev.offerflow.parsing.ParsingModels.*;
import static dev.offerflow.providers.OpenAiFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OpenAiFileProviderTest {
	@TempDir Path temp;

	@ParameterizedTest @EnumSource(value = AssetModels.Format.class, names = {"WAV", "PNG", "JPEG", "PDF"})
	void sendsTheExactBoundedSpoolBytesUsingTheDeclaredOfficialProtocol(AssetModels.Format format) throws Exception {
		var bytes = switch (format) {
			case WAV -> SyntheticAssets.wav();
			case PDF -> SyntheticAssets.pdf(2, false, 1);
			default -> SyntheticAssets.image(format == AssetModels.Format.PNG ? "png" : "jpg", 24, 16);
		};
		var media = new AssetModels.Media(format, SyntheticAssets.sha256(bytes), bytes.length,
			format.kind() == AssetModels.Kind.AUDIO ? 1000L : null, format.kind() == AssetModels.Kind.IMAGE ? 24 : null,
			format.kind() == AssetModels.Kind.IMAGE ? 16 : null, format == AssetModels.Format.PDF ? 2 : null);
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON); var spool = new AssetSpool(temp.toRealPath(), "worker")) {
			var source = source(media, stub.settings().parseQuote(JSON, media));
			var inputs = mock(OriginalInputs.class);
			var file = spool.receive(new ByteArrayInputStream(bytes), bytes.length);
			when(inputs.open(eq(source.row().ownerId()), eq(source.row().assetId()), eq(4L), eq(media), anyLong(), any())).thenReturn(file);
			stub.respond(request -> {
				if (format == AssetModels.Format.WAV) {
					assertThat(request.path()).isEqualTo("/v1/audio/transcriptions");
					assertThat(request.contentType()).startsWith("multipart/form-data; boundary=");
					var multipart = new String(request.body(), StandardCharsets.ISO_8859_1);
					assertThat(multipart).contains("name=\"model\"\r\n\r\ngpt-transcribe", "filename=\"source.wav\"", "Content-Type: audio/wav");
					var marker = "Content-Type: audio/wav\r\n\r\n";
					var offset = multipart.indexOf(marker) + marker.length();
					assertThat(Arrays.copyOfRange(request.body(), offset, offset + bytes.length)).isEqualTo(bytes);
					return Reply.json(Map.of("text", "Synthetic audio transcript", "usage", Map.of("type", "duration", "seconds", 1)));
				}
				var item = request.json().path("input").get(0).path("content").get(1);
				if (format == AssetModels.Format.PDF) {
					assertThat(item.path("type").asString()).isEqualTo("input_file");
					assertThat(item.path("filename").asString()).isEqualTo("source.pdf");
					assertThat(item.has("file_id")).isFalse(); assertThat(item.has("file_url")).isFalse();
				} else assertThat(item.path("type").asString()).isEqualTo("input_image");
				var data = item.path(format == AssetModels.Format.PDF ? "file_data" : "image_url").asString();
				assertThat(data).startsWith("data:" + format.contentType() + ";base64,");
				assertThat(Base64.getDecoder().decode(data.substring(data.indexOf(',') + 1))).isEqualTo(bytes);
				if (request.path().endsWith("/input_tokens")) return count(10);
				assertThat(request.path()).isEqualTo("/v1/responses");
				assertThat(request.json().path("store").booleanValue()).isFalse();
				assertThat(request.json().path("stream").booleanValue()).isFalse();
				assertThat(request.json().path("max_output_tokens").intValue()).isEqualTo(stub.settings().maxOutputTokens());
				return text("{\"text\":\"Synthetic visible text\",\"unrecognized\":false}", 6L);
			});
			var result = new OpenAiFileProvider(stub.settings(), client, inputs, JSON).parse(source, new ProviderCall(() -> {}));
			assertThat(result.units()).isEqualTo(format == AssetModels.Format.WAV ? 100L : 51L);
			assertThat(TranscriptAssembler.unlocated(result)).allSatisfy(segment -> {
				assertThat(segment.page()).isNull(); assertThat(segment.startMillis()).isNull(); assertThat(segment.endMillis()).isNull();
			});
			assertThat(stub.requests()).hasSize(format == AssetModels.Format.WAV ? 1 : 2);
			assertThat(Files.exists(file.path())).isFalse();
		}
	}

	@Test void pdfPageAndByteLimitsFailBeforeOriginalReadingAndNeverFallBackToDemo() throws Exception {
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON)) {
			var inputs = mock(OriginalInputs.class);
			var provider = new OpenAiFileProvider(stub.settings(), client, inputs, JSON);
			assertThat(provider.quote(new AssetModels.Media(AssetModels.Format.PDF, "a".repeat(64),
				10_000_000, null, null, null, 20)).maximumUnits()).isEqualTo(49152);
			for (var media : List.of(
					new AssetModels.Media(AssetModels.Format.PDF, "a".repeat(64), 100, null, null, null, 21),
					new AssetModels.Media(AssetModels.Format.PDF, "a".repeat(64), 10_000_001, null, null, null, 1))) {
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> provider.quote(media))
					.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INPUT_TOO_LARGE));
			}
			assertThat(stub.requests()).isEmpty();
			verifyNoInteractions(inputs);
		}
	}

	@Test void missingUsageCanCarryValidatedTextButAnInventedLocatorOrExtraFieldCannot() throws Exception {
		var bytes = SyntheticAssets.image("png", 2, 2);
		var media = new AssetModels.Media(AssetModels.Format.PNG, SyntheticAssets.sha256(bytes), bytes.length, null, 2, 2, null);
		try (var stub = new OpenAiFixture(); var client = new OpenAiClient(stub.settings(), JSON); var spool = new AssetSpool(temp.toRealPath(), "worker")) {
			var inputs = mock(OriginalInputs.class);
			when(inputs.open(any(), any(), anyLong(), any(), anyLong(), any())).thenAnswer(call ->
				spool.receive(new ByteArrayInputStream(bytes), bytes.length));
			var provider = new OpenAiFileProvider(stub.settings(), client, inputs, JSON);
			var source = source(media, provider.quote(media));
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10)
				: text("{\"text\":\"Synthetic content\",\"unrecognized\":false}", null));
			assertThat(provider.parse(source, new ProviderCall(() -> {})).units()).isNull();
			stub.respond(request -> request.path().endsWith("/input_tokens") ? count(10)
				: text("{\"text\":\"Synthetic content\",\"unrecognized\":false,\"page\":1}", 0L));
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> provider.parse(source, new ProviderCall(() -> {})))
				.satisfies(failure -> assertThat(failure.chargedMicros()).isEqualTo(60L));
		}
	}

	private static Source source(AssetModels.Media media, UsageModels.Quote quote) {
		var id = UUID.randomUUID();
		var row = new Row(id, UUID.randomUUID(), UUID.randomUUID(), id, null, UUID.randomUUID(), 4, media.sha256(),
			JSON.writeValueAsString(media), Scenario.SUCCESS, OpenAiSettings.PARSE_VERSION, JSON.writeValueAsString(quote), null, Instant.now());
		return new Source(row, media, quote);
	}
}
