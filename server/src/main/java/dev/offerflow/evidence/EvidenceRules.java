package dev.offerflow.evidence;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import dev.offerflow.common.AppException;
import dev.offerflow.evidence.EvidenceModels.Body;

public final class EvidenceRules {
	private EvidenceRules() {}

	public static void text(String text, boolean unrecognized) {
		if (text == null || text.length() > 2000 || (unrecognized ? !text.isEmpty() : blank(text))
				|| text.codePoints().anyMatch(value -> invalidSurrogate(value)
					|| (Character.isISOControl(value) && value != '\n' && value != '\t'))) {
			throw invalid("确认的文字不能为空；无法确认的片段须留空。每段最多 2,000 字符，不支持控制字符。");
		}
	}

	public static String reason(String reason) {
		if (reason == null || blank(reason) || reason.length() > 500
				|| reason.codePoints().anyMatch(value -> invalidSurrogate(value) || Character.isISOControl(value))) {
			throw invalid("请填写不超过 500 字符的单行修订说明。");
		}
		return reason.strip();
	}

	public static void document(List<Body> bodies) {
		if (bodies == null || bodies.isEmpty() || bodies.size() > 100) throw invalid("证据文档须包含 1 至 100 个片段。");
		var ids = new HashSet<UUID>();
		int characters = 0;
		for (int index = 0; index < bodies.size(); index++) {
			var body = bodies.get(index);
			if (body == null || body.id() == null || !ids.add(body.id()) || body.position() != index + 1) {
				throw invalid("证据片段身份或顺序不完整。");
			}
			text(body.text(), body.unrecognized());
			characters += body.text().length();
		}
		if (characters > 20000) throw invalid("一份证据文档的文字总量不能超过 20,000 字符。");
	}

	private static AppException invalid(String message) {
		return new AppException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_EVIDENCE_CONTENT", message);
	}

	private static boolean invalidSurrogate(int value) { return value >= 0xd800 && value <= 0xdfff; }

	private static boolean blank(String value) {
		// Include browser trim's non-breaking spaces and BOM without trimming stored evidence.
		return value.codePoints().allMatch(point -> Character.isWhitespace(point) || Character.isSpaceChar(point) || point == 0xfeff);
	}
}
