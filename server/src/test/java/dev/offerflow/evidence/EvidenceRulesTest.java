package dev.offerflow.evidence;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import dev.offerflow.common.AppException;
import dev.offerflow.evidence.EvidenceModels.Body;
import static org.assertj.core.api.Assertions.*;

class EvidenceRulesTest {
	@ParameterizedTest(name = "invalid text case {index}")
	@MethodSource("invalidText")
	void rejectsAmbiguousUnknownsBlankConfirmedTextAndUnsafeCharacters(String text, boolean unknown) {
		invalid(() -> EvidenceRules.text(text, unknown));
	}
	static Stream<Arguments> invalidText() {
		return Stream.of(Arguments.of(null, false), Arguments.of("", false), Arguments.of(" \n\t", false),
			Arguments.of("guessed", true), Arguments.of("a\u0000b", false), Arguments.of("\ud800", false),
			Arguments.of("\udc00", false), Arguments.of("a".repeat(2001), false),
			Arguments.of("\u00a0", false), Arguments.of("\u2007", false),
			Arguments.of("\u202f", false), Arguments.of("\ufeff", false));
	}

	@Test void acceptsExactTextBoundaryAndIntactUnicodeWithoutDiscardingLineBreaks() {
		assertThatCode(() -> EvidenceRules.text("a".repeat(2000), false)).doesNotThrowAnyException();
		assertThatCode(() -> EvidenceRules.text("\ud83d\ude00".repeat(1000), false)).doesNotThrowAnyException();
		assertThatCode(() -> EvidenceRules.text("first\n\tsecond", false)).doesNotThrowAnyException();
		assertThatCode(() -> EvidenceRules.text("\u00a0intact text\u00a0", false)).doesNotThrowAnyException();
		assertThatCode(() -> EvidenceRules.text("", true)).doesNotThrowAnyException();
	}

	@Test void enforcesTheMeasuredWholeDocumentLimitIndependentlyOfThePerFragmentLimit() {
		var bodies = new ArrayList<Body>();
		for (int n = 1; n <= 10; n++) bodies.add(new Body(UUID.randomUUID(), n, "a".repeat(2000), false));
		bodies.add(new Body(UUID.randomUUID(), 11, "", true));
		assertThat(bodies.stream().mapToInt(body -> body.text().length()).sum()).isEqualTo(20000);
		assertThatCode(() -> EvidenceRules.document(bodies)).doesNotThrowAnyException();
		bodies.set(10, new Body(bodies.get(10).id(), 11, "a", false));
		assertThat(bodies.stream().mapToInt(body -> body.text().length()).sum()).isEqualTo(20001);
		invalid(() -> EvidenceRules.document(bodies));
	}

	@Test void rejectsMissingDuplicateAndMisorderedIdentitiesWithoutInventingReplacements() {
		var id = UUID.randomUUID();
		invalid(() -> EvidenceRules.document(List.of()));
		invalid(() -> EvidenceRules.document(List.of(new Body(id, 2, "a", false))));
		invalid(() -> EvidenceRules.document(List.of(new Body(id, 1, "a", false), new Body(id, 2, "b", false))));
		var bodies = new ArrayList<Body>();
		for (int n = 1; n <= 100; n++) bodies.add(new Body(UUID.randomUUID(), n, "a", false));
		assertThatCode(() -> EvidenceRules.document(bodies)).doesNotThrowAnyException();
		bodies.add(new Body(UUID.randomUUID(), 101, "a", false));
		invalid(() -> EvidenceRules.document(bodies));
	}

	@Test void requiresABoundedSingleLineReasonAndDoesNotAllowMalformedUnicode() {
		assertThat(EvidenceRules.reason("  correction  ")).isEqualTo("correction");
		assertThat(EvidenceRules.reason("a".repeat(500))).hasSize(500);
		for (var reason : List.of("", " ", "a".repeat(501), "a\nb", "a\tb", "\ud800", "\u00a0\ufeff")) {
			invalid(() -> EvidenceRules.reason(reason));
		}
	}

	private static void invalid(Runnable action) {
		assertThatExceptionOfType(AppException.class).isThrownBy(action::run)
			.satisfies(error -> assertThat(error.code()).isEqualTo("INVALID_EVIDENCE_CONTENT"));
	}
}
