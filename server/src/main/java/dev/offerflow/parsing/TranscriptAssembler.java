package dev.offerflow.parsing;

import java.util.*;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.parsing.ParsingModels.*;

public final class TranscriptAssembler {
	private static final long WINDOW_MILLIS = 600_000;
	private static final long OVERLAP_MILLIS = 10_000;
	private static final int MAX_SEGMENTS = 100;
	private static final int MAX_TEXT = 120;
	private TranscriptAssembler() {}

	public static List<ChunkWindow> windows(long durationMillis) {
		if (durationMillis < 1 || durationMillis > 3_600_000) throw invalid();
		var result = new ArrayList<ChunkWindow>();
		for (long start = 0; start < durationMillis; start += WINDOW_MILLIS - OVERLAP_MILLIS) {
			var duration = Math.min(WINDOW_MILLIS, durationMillis - start);
			result.add(new ChunkWindow(result.size(), start, duration));
			if (start + duration == durationMillis) break;
		}
		return List.copyOf(result);
	}

	public static List<Segment> assemble(AssetModels.Media media, ProviderResult response) {
		if (response == null || response.audio() == null || response.fragments() == null) throw invalid();
		if (media.format().kind() == AssetModels.Kind.AUDIO) {
			if (!response.fragments().isEmpty()) throw invalid();
			return audio(windows(media.durationMillis()), response.audio());
		}
		if (!response.audio().isEmpty() || response.fragments().isEmpty() || response.fragments().size() > MAX_SEGMENTS) throw invalid();
		var result = new ArrayList<Segment>();
		var pages = new HashSet<Integer>();
		int previousPage = 0;
		for (var fragment : response.fragments()) {
			if (fragment == null) throw invalid();
			text(fragment.text(), fragment.unrecognized());
			if (media.format().kind() == AssetModels.Kind.IMAGE) {
				if (fragment.page() != null) throw invalid();
			} else {
				if (fragment.page() == null || fragment.page() < 1 || fragment.page() > media.pages()
						|| fragment.page() < previousPage) throw invalid();
				previousPage = fragment.page();
				pages.add(fragment.page());
			}
			result.add(new Segment("s" + (result.size() + 1), null, null, fragment.page(), fragment.text(), fragment.unrecognized()));
		}
		if (media.format().kind() == AssetModels.Kind.PDF && pages.size() != media.pages()) throw new ParsingFailure(Problem.MISSING_CHUNKS);
		return List.copyOf(result);
	}

	public static List<Segment> audio(List<ChunkWindow> expected, List<AudioChunk> chunks) {
		return audio(expected, chunks, MAX_TEXT);
	}

	public static List<Segment> localAudio(AssetModels.Media media, ProviderResult response) {
		if (media.format() != AssetModels.Format.WAV || response.audio() == null
				|| response.fragments() == null || !response.fragments().isEmpty()) throw invalid();
		var result = audio(windows(media.durationMillis()), response.audio(), 1000);
		validateLocalAudio(media, result);
		return result;
	}

	private static List<Segment> audio(List<ChunkWindow> expected, List<AudioChunk> chunks, int maxText) {
		if (expected == null || expected.isEmpty() || expected.size() > 7 || chunks == null) throw invalid();
		if (chunks.size() != expected.size()) throw new ParsingFailure(Problem.MISSING_CHUNKS);
		var byIndex = new HashMap<Integer, AudioChunk>();
		for (var chunk : chunks) {
			if (chunk == null || chunk.index() < 0 || chunk.index() >= expected.size()
					|| byIndex.putIfAbsent(chunk.index(), chunk) != null) throw invalid();
		}
		record Located(int chunk, long start, long end, String text, boolean unrecognized) {}
		var positioned = new ArrayList<Located>();
		long coveredEnd = 0;
		for (int index = 0; index < expected.size(); index++) {
			var window = expected.get(index);
			if (window == null || window.index() != index || window.offsetMillis() < 0 || window.durationMillis() < 1
					|| window.durationMillis() > WINDOW_MILLIS || window.offsetMillis() > coveredEnd
					|| window.offsetMillis() + window.durationMillis() > 3_600_000
					|| (index > 0 && window.offsetMillis() <= expected.get(index - 1).offsetMillis())) throw invalid();
			coveredEnd = Math.max(coveredEnd, window.offsetMillis() + window.durationMillis());
			var chunk = byIndex.get(index);
			if (chunk == null) throw new ParsingFailure(Problem.MISSING_CHUNKS);
			if (chunk.utterances() == null || chunk.utterances().isEmpty()) throw invalid();
			for (var utterance : chunk.utterances()) {
				if (utterance == null || utterance.startMillis() < 0 || utterance.endMillis() <= utterance.startMillis()
						|| utterance.endMillis() > window.durationMillis()) throw invalid();
				text(utterance.text(), utterance.unrecognized(), maxText);
				positioned.add(new Located(index, window.offsetMillis() + utterance.startMillis(),
					window.offsetMillis() + utterance.endMillis(), utterance.text(), utterance.unrecognized()));
				if (positioned.size() > MAX_SEGMENTS * 2) throw invalid();
			}
		}
		positioned.sort(Comparator.comparingLong(Located::start).thenComparingLong(Located::end).thenComparingInt(Located::chunk));
		var accepted = new ArrayList<Located>();
		for (var item : positioned) {
			// Only exact text at the same global interval in different chunks is deduplicated.
			var duplicate = accepted.stream().anyMatch(prior -> prior.chunk() != item.chunk() && !item.unrecognized()
				&& !prior.unrecognized() && prior.text().equals(item.text()) && prior.start() == item.start() && prior.end() == item.end());
			if (!duplicate) accepted.add(item);
		}
		if (accepted.size() > MAX_SEGMENTS) throw invalid();
		var result = new ArrayList<Segment>();
		for (var item : accepted) result.add(new Segment("s" + (result.size() + 1), item.start(), item.end(), null, item.text(), item.unrecognized()));
		return List.copyOf(result);
	}

	static void validateSegments(AssetModels.Media media, List<Segment> segments) {
		validateSegments(media, segments, MAX_TEXT);
	}

	static void validateLocalAudio(AssetModels.Media media, List<Segment> segments) {
		if (media.format() != AssetModels.Format.WAV || media.durationMillis() == null
				|| media.durationMillis() > dev.offerflow.providers.LocalAsrSettings.MAX_DURATION_MILLIS
				|| segments == null || segments.size() > dev.offerflow.providers.LocalAsrSettings.MAX_SEGMENTS) throw invalid();
		validateSegments(media, segments, 1000);
		if (segments.stream().anyMatch(segment -> segment.unrecognized()
				|| segment.text().codePoints().anyMatch(point -> point >= 0xd800 && point <= 0xdfff)
				|| segment.text().codePoints().noneMatch(point ->
					!Character.isWhitespace(point) && !Character.isSpaceChar(point) && point != 0xfeff))) throw invalid();
		if (segments.stream().mapToInt(segment -> segment.text().length()).sum() > dev.offerflow.providers.LocalAsrSettings.MAX_TEXT) throw invalid();
	}

	private static void validateSegments(AssetModels.Media media, List<Segment> segments, int maxText) {
		if (segments == null || segments.isEmpty() || segments.size() > MAX_SEGMENTS) throw invalid();
		long previousStart = -1;
		int previousPage = 0;
		var pages = new HashSet<Integer>();
		for (int index = 0; index < segments.size(); index++) {
			var segment = segments.get(index);
			if (segment == null || !("s" + (index + 1)).equals(segment.id())) throw invalid();
			text(segment.text(), segment.unrecognized(), maxText);
			if (media.format().kind() == AssetModels.Kind.AUDIO) {
				if (segment.startMillis() == null || segment.endMillis() == null || segment.page() != null
						|| segment.startMillis() < 0 || segment.startMillis() < previousStart
						|| segment.endMillis() <= segment.startMillis() || segment.endMillis() > media.durationMillis()) throw invalid();
				previousStart = segment.startMillis();
			} else {
				if (segment.startMillis() != null || segment.endMillis() != null) throw invalid();
				if (media.format().kind() == AssetModels.Kind.IMAGE) {
					if (segment.page() != null) throw invalid();
				} else {
					if (segment.page() == null || segment.page() < 1 || segment.page() > media.pages() || segment.page() < previousPage) throw invalid();
					previousPage = segment.page();
					pages.add(segment.page());
				}
			}
		}
		if (media.format().kind() == AssetModels.Kind.PDF && pages.size() != media.pages()) throw new ParsingFailure(Problem.MISSING_CHUNKS);
	}

	public static List<Segment> unlocated(ProviderResult response) {
		if (response == null || response.audio() == null || !response.audio().isEmpty() || response.fragments() == null
				|| response.fragments().size() != 1 || response.fragments().getFirst() == null
				|| response.fragments().getFirst().page() != null) throw invalid();
		var fragment = response.fragments().getFirst();
		var text = fragment.text();
		if (text == null || text.length() > 8000) throw invalid();
		var result = new ArrayList<Segment>();
		if (fragment.unrecognized()) result.add(new Segment("s1", null, null, null, text, true));
		else {
			for (int offset = 0; offset < text.length();) {
				int end = Math.min(offset + 1000, text.length());
				if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
				result.add(new Segment("s" + (result.size() + 1), null, null, null, text.substring(offset, end), false));
				offset = end;
			}
		}
		validateUnlocated(result);
		return List.copyOf(result);
	}

	static void validateUnlocated(List<Segment> segments) {
		// Preserving surrogate pairs can require a ninth part without increasing the 8000-character total.
		if (segments == null || segments.isEmpty() || segments.size() > 9) throw invalid();
		int total = 0;
		boolean recognized = false;
		for (int index = 0; index < segments.size(); index++) {
			var part = segments.get(index);
			if (part == null || !("s" + (index + 1)).equals(part.id()) || part.startMillis() != null || part.endMillis() != null
					|| part.page() != null || part.text() == null || part.text().length() > 1000
					|| (part.unrecognized() && (!part.text().isEmpty() || segments.size() != 1))
					|| part.text().codePoints().anyMatch(value -> (value >= 0xd800 && value <= 0xdfff)
						|| (Character.isISOControl(value) && value != '\n' && value != '\t'))) throw invalid();
			total += part.text().length();
			recognized |= part.text().codePoints().anyMatch(value ->
				!Character.isWhitespace(value) && !Character.isSpaceChar(value) && value != 0xfeff);
		}
		if (total > 8000 || !recognized && !segments.getFirst().unrecognized()) throw invalid();
	}

	private static void text(String text, boolean unrecognized) {
		text(text, unrecognized, MAX_TEXT);
	}
	private static void text(String text, boolean unrecognized, int maximum) {
		if (text == null || text.length() > maximum || text.codePoints().anyMatch(point -> Character.isISOControl(point)
				&& !(maximum == 1000 && (point == '\n' || point == '\t')))
				|| (unrecognized ? !text.isEmpty() : text.isBlank())) throw invalid();
	}
	private static ParsingFailure invalid() { return new ParsingFailure(Problem.INVALID_RESPONSE); }
}
