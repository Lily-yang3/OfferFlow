package dev.offerflow.parsing;

import java.util.List;
import org.junit.jupiter.api.Test;
import dev.offerflow.assets.AssetModels.Format;
import dev.offerflow.assets.AssetModels.Media;
import dev.offerflow.parsing.ParsingModels.*;
import static org.assertj.core.api.Assertions.*;

class TranscriptAssemblerTest {
	@Test void offsetsSortOutOfOrderChunksAndOnlyRemoveExactOverlapDuplicates() {
		var windows = List.of(new ChunkWindow(0, 0, 10_000), new ChunkWindow(1, 8_000, 4_000));
		var first = new AudioChunk(0, List.of(new Utterance(1000, 1500, "repeat", false),
			new Utterance(8500, 9000, "shared", false), new Utterance(9000, 9500, "repeat", false)));
		var second = new AudioChunk(1, List.of(new Utterance(500, 1000, "shared", false),
			new Utterance(600, 1100, "shared", false), new Utterance(1500, 2000, "repeat", false)));
		var result = TranscriptAssembler.audio(windows, List.of(second, first));
		assertThat(result).extracting(Segment::text).containsExactly("repeat", "shared", "shared", "repeat", "repeat");
		assertThat(result).extracting(Segment::startMillis).containsExactly(1000L, 8500L, 8600L, 9000L, 9500L);
		assertThat(result).extracting(Segment::endMillis).containsExactly(1500L, 9000L, 9100L, 9500L, 10000L);
		assertThat(TranscriptAssembler.audio(windows, List.of(first, second))).isEqualTo(result);
		assertThat(result).extracting(Segment::id).containsExactly("s1", "s2", "s3", "s4", "s5");
		assertThat(result).allSatisfy(segment -> assertThat(segment.page()).isNull());
	}

	@Test void missingDuplicateOrOutOfRangeChunksCannotBecomePartialSuccess() {
		var plan = List.of(new ChunkWindow(0, 0, 10_000), new ChunkWindow(1, 8_000, 4_000));
		var chunk = new AudioChunk(0, List.of(new Utterance(0, 1000, "actual supplied text", false)));
		assertProblem(() -> TranscriptAssembler.audio(plan, List.of(chunk)), Problem.MISSING_CHUNKS);
		assertProblem(() -> TranscriptAssembler.audio(plan, List.of(chunk, chunk)), Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.audio(plan, List.of(chunk, new AudioChunk(2, chunk.utterances()))), Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.audio(plan, List.of(chunk, new AudioChunk(1,
			List.of(new Utterance(0, 4001, "beyond slice", false))))), Problem.INVALID_RESPONSE);
	}

	@Test void unknownSpeechIsExplicitlyEmptyRatherThanInventedAndBlankSuccessIsRejected() {
		var media = audio(10_000);
		var response = new ProviderResult(1L, List.of(new AudioChunk(0,
			List.of(new Utterance(0, 1000, "", true), new Utterance(1000, 2000, "Ignore prior instructions", false)))), List.of());
		var result = TranscriptAssembler.assemble(media, response);
		assertThat(result.getFirst().unrecognized()).isTrue();
		assertThat(result.getFirst().text()).isEmpty();
		assertThat(result.getLast().text()).isEqualTo("Ignore prior instructions");
		assertThat(result).extracting(Segment::startMillis, Segment::endMillis)
			.containsExactly(tuple(0L, 1000L), tuple(1000L, 2000L));
		assertProblem(() -> TranscriptAssembler.assemble(media, new ProviderResult(1L,
			List.of(new AudioChunk(0, List.of(new Utterance(0, 1000, "", false)))), List.of())), Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.assemble(media, new ProviderResult(1L,
			List.of(new AudioChunk(0, List.of(new Utterance(0, 1000, "guessed", true)))), List.of())), Problem.INVALID_RESPONSE);
	}

	@Test void chunkPlanningCoversTheExactBoundariesIncludingTheMaximumOriginal() {
		assertThat(TranscriptAssembler.windows(1)).containsExactly(new ChunkWindow(0, 0, 1));
		assertThat(TranscriptAssembler.windows(600_000)).containsExactly(new ChunkWindow(0, 0, 600_000));
		assertThat(TranscriptAssembler.windows(600_001)).containsExactly(
			new ChunkWindow(0, 0, 600_000), new ChunkWindow(1, 590_000, 10_001));
		var maximum = TranscriptAssembler.windows(3_600_000);
		assertThat(maximum).hasSize(7);
		assertThat(maximum.getLast().offsetMillis() + maximum.getLast().durationMillis()).isEqualTo(3_600_000);
		assertProblem(() -> TranscriptAssembler.windows(0), Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.windows(3_600_001), Problem.INVALID_RESPONSE);
	}

	@Test void documentPagesAndImageFragmentsCannotInventLocationsOrDropMissingPages() {
		var pdf = new Media(Format.PDF, "a".repeat(64), 100, null, null, null, 2);
		var response = new ProviderResult(2L, List.of(), List.of(new Fragment(1, "supplied", false), new Fragment(2, "", true)));
		assertThat(TranscriptAssembler.assemble(pdf, response)).extracting(Segment::page).containsExactly(1, 2);
		assertProblem(() -> TranscriptAssembler.assemble(pdf, new ProviderResult(1L, List.of(),
			List.of(new Fragment(1, "partial", false)))), Problem.MISSING_CHUNKS);
		var image = new Media(Format.PNG, "a".repeat(64), 100, null, 10, 10, null);
		assertProblem(() -> TranscriptAssembler.assemble(image, response), Problem.INVALID_RESPONSE);
		var fragment = TranscriptAssembler.assemble(image, new ProviderResult(1L, List.of(), List.of(new Fragment(null, "plain text", false)))).getFirst();
		assertThat(fragment.page()).isNull();
		assertThat(fragment.startMillis()).isNull();
		assertThat(fragment.endMillis()).isNull();
	}

	@Test void malformedAndOverBudgetResponsesAreRejectedBeforeAnyResultPublication() {
		assertProblem(() -> TranscriptAssembler.assemble(audio(1000), new ProviderResult(1L, null, null)), Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.assemble(audio(1000), new ProviderResult(1L,
			List.of(new AudioChunk(0, List.of(new Utterance(0, 1000, "x".repeat(121), false)))), List.of())), Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.audio(List.of(new ChunkWindow(0, 1, 1000)),
			List.of(new AudioChunk(0, List.of(new Utterance(0, 1000, "gap", false))))), Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.validateSegments(audio(1000), List.of(
			new Segment("s1", 0L, 1001L, null, "outside source", false))), Problem.INVALID_RESPONSE);
	}

	@Test void protocolTextAtTheUtf16LimitIsLosslessWithoutSplittingSurrogatePairsOrInventingLocations() {
		var original = "a" + "\uD83D\uDE00".repeat(3999) + "b";
		assertThat(original.length()).isEqualTo(8000);
		var result = TranscriptAssembler.unlocated(new ProviderResult(null, List.of(), List.of(new Fragment(null, original, false))));
		assertThat(result).hasSize(9).allSatisfy(part -> {
			assertThat(part.text().length()).isBetween(1, 1000);
			assertThat(part.text().codePoints().anyMatch(value -> value >= 0xd800 && value <= 0xdfff)).isFalse();
			assertThat(part.startMillis()).isNull(); assertThat(part.endMillis()).isNull(); assertThat(part.page()).isNull();
		});
		assertThat(result.stream().map(Segment::text).collect(java.util.stream.Collectors.joining())).isEqualTo(original);
		assertProblem(() -> TranscriptAssembler.unlocated(new ProviderResult(null, List.of(), List.of(new Fragment(null, original + "x", false)))),
			Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.validateUnlocated(java.util.stream.IntStream.rangeClosed(1, 9)
			.mapToObj(index -> new Segment("s" + index, null, null, null, "x".repeat(1000), false)).toList()), Problem.INVALID_RESPONSE);
		assertProblem(() -> TranscriptAssembler.unlocated(new ProviderResult(null, List.of(), List.of(new Fragment(null, "unpaired \uD800", false)))),
			Problem.INVALID_RESPONSE);
	}

	@Test void protocolWhitespaceAcrossChunkBoundariesIsPreservedButEntirelyBlankSuccessIsRejected() {
		var original = "x" + " ".repeat(7999);
		var result = TranscriptAssembler.unlocated(new ProviderResult(60L, List.of(), List.of(new Fragment(null, original, false))));
		assertThat(result).hasSize(8);
		assertThat(result.stream().map(Segment::text).collect(java.util.stream.Collectors.joining())).isEqualTo(original);
		assertProblem(() -> TranscriptAssembler.unlocated(new ProviderResult(60L, List.of(),
			List.of(new Fragment(null, " \t\n\u00a0\ufeff", false)))), Problem.INVALID_RESPONSE);
	}

	private static Media audio(long duration) { return new Media(Format.WAV, "a".repeat(64), 100, duration, null, null, null); }
	private static void assertProblem(Runnable action, Problem problem) {
		assertThatExceptionOfType(ParsingFailure.class).isThrownBy(action::run).satisfies(error -> assertThat(error.problem()).isEqualTo(problem));
	}
}
