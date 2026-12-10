package dev.offerflow.providers;

import java.util.List;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.agents.AgentModels.DecisionKind;
import dev.offerflow.agents.AgentRules;

final class OpenAiReviewSchema {
	private static final String EVIDENCE_ID = "An evidence fragment ID: copy evidence_id unchanged from one search_evidence "
		+ "result.items entry. Never use asset_id (the file/material ID).";
	private static final String REVISION_ID = "Copy revision_id unchanged from the same search_evidence result.items entry "
		+ "as evidence_id. Keep that returned pair together; do not substitute another source or version.";
	private OpenAiReviewSchema() {}

	static void configure(ObjectNode request, JsonMapper json, boolean simulated) {
		request.set("tools", tools(json));
		request.put("parallel_tool_calls", false).put("tool_choice", "auto");
		var format = request.putObject("text").putObject("format").put("type", "json_schema")
			.put("name", "review_decision").put("strict", true);
		format.set("schema", decision(json, OpenAiSettings.REVIEW_VERSION, simulated, false));
	}

	static ArrayNode tools(JsonMapper json) {
		var tools = json.createArrayNode();
		for (var name : AgentRules.TOOLS) {
			var tool = tools.addObject().put("type", "function").put("name", name).put("strict", true)
				.put("description", "Read-only, owner- and input-bound application operation. It cannot authorize or perform writes.");
			var parameters = object(json);
			tool.set("parameters", parameters);
			var properties = parameters.putObject("properties");
			switch (name) {
				case "get_case_context" -> { }
				case "search_evidence" -> {
					tool.put("description", tool.path("description").asString()
						+ " Search the explicitly selected evidence revisions first to obtain fragment IDs. Returns items containing "
						+ "evidence_id, revision_id, asset_id, text and simulated, plus total_matches and truncated. "
						+ "Only evidence_id identifies a fragment; asset_id identifies its file/material. "
						+ "Use the evidence_id/revision_id pair from the same returned item for detail requests and citations.");
					properties.putObject("query").put("type", "string").put("maxLength", 200)
						.put("description", "Case-insensitive literal substring of recognized fragment text, not semantic search "
							+ "or asset metadata/goal matching. An empty string browses recognized fragments in only the selected revisions. "
							+ "Zero matches do not establish that a selected source is missing.");
					properties.putObject("per_source").put("type", "integer").put("minimum", 1).put("maximum", 3)
						.put("description", "Maximum matching fragments per selected source. Start with 1. total_matches counts all "
							+ "matching recognized fragments; truncated indicates matches omitted by this limit.");
				}
				case "get_evidence_detail" -> {
					tool.put("description", tool.path("description").asString()
						+ " Read one evidence fragment using an unchanged evidence_id/revision_id pair returned by search_evidence. "
						+ "selected_sources.asset_id is a file/material ID, not an evidence_id. Search first; never guess or convert IDs.");
					properties.putObject("evidence_id").put("type", "string").put("description", EVIDENCE_ID);
					properties.putObject("revision_id").put("type", "string").put("description", REVISION_ID);
				}
				case "get_calendar", "propose_slots" -> {
					properties.putObject("from").put("type", "string");
					properties.putObject("to").put("type", "string");
					if (name.equals("propose_slots")) {
						properties.putObject("duration_minutes").put("type", "integer").put("minimum", 1).put("maximum", 240);
						properties.putObject("deadline").put("type", "string");
					}
				}
				case "get_learning_history" -> properties.putObject("limit").put("type", "integer").put("minimum", 1).put("maximum", 5);
				default -> throw new IllegalStateException("Tool schema is missing");
			}
			requireAll(parameters);
		}
		return tools;
	}

	static ObjectNode decision(JsonMapper json, String version, boolean simulated, boolean businessTools) {
		var schema = object(json);
		var properties = schema.putObject("properties");
		var kinds = properties.putObject("kind").put("type", "string").putArray("enum").add("CONTINUE").add("WAIT").add("REPORT");
		if (!businessTools) properties.putObject("tools").put("type", "null");
		else {
			kinds.add("TOOLS");
			var alternatives = properties.putObject("tools").putArray("anyOf");
			alternatives.addObject().put("type", "null");
			var choices = alternatives.addObject().put("type", "array").put("minItems", 1).put("maxItems", 5)
				.putObject("items").putArray("anyOf");
			for (var tool : tools(json)) {
				var choice = object(json);
				var fields = choice.putObject("properties");
				fields.putObject("name").put("type", "string").putArray("enum").add(tool.path("name").asString());
				fields.set("arguments", tool.path("parameters").deepCopy());
				requireAll(choice);
				choices.add(choice);
			}
		}
		var reports = properties.putObject("report").putArray("anyOf");
		reports.addObject().put("type", "null");
		reports.addObject().put("$ref", "#/$defs/report");
		var missing = properties.putObject("missing_information");
		missing.putArray("type").add("array").add("null");
		var missingItem = missing.putObject("items").put("type", "string").put("maxLength", 500);
		missing.put("maxItems", 20);
		var summary = properties.putObject("summary").put("type", "string").put("maxLength", 500);
		requireAll(schema);

		var definitions = schema.putObject("$defs");
		var citation = object(json);
		var citationProperties = citation.putObject("properties");
		citationProperties.putObject("evidence_id").put("type", "string").put("description", EVIDENCE_ID);
		citationProperties.putObject("revision_id").put("type", "string").put("description", REVISION_ID);
		requireAll(citation);
		definitions.set("citation", citation);
		var statement = object(json);
		var statementProperties = statement.putObject("properties");
		statementProperties.putObject("text").put("type", "string").put("maxLength", 1000);
		array(statementProperties, "citations", "#/$defs/citation", 1, 20);
		requireAll(statement);
		definitions.set("statement", statement);
		var report = object(json);
		var reportProperties = report.putObject("properties");
		reportProperties.putObject("schema_version").put("type", "integer").putArray("enum").add(1);
		reportProperties.putObject("model_version").put("type", "string").putArray("enum").add(version);
		reportProperties.putObject("simulated").put("type", "boolean").putArray("enum").add(simulated);
		for (var field : List.of("observations", "inferences", "recommendations")) {
			array(reportProperties, field, "#/$defs/statement", 1, field.equals("recommendations") ? 10 : 12);
		}
		reportProperties.putObject("missing_information").put("type", "array").put("maxItems", 20)
			.putObject("items").put("type", "string").put("maxLength", 500);
		array(reportProperties, "sources", "#/$defs/citation", 1, 20);
		requireAll(report);
		definitions.set("report", report);
		if (businessTools) {
			summary.put("minLength", 1).put("description", "Nonblank text without NUL characters.");
			missingItem.put("minLength", 1).put("description", "Nonblank text without NUL characters.");
			var branches = schema.putArray("anyOf");
			for (var kind : DecisionKind.values()) {
				var fields = branches.addObject().putObject("properties");
				fields.putObject("kind").putArray("enum").add(kind.name());
				fields.putObject("tools").put("type", kind == DecisionKind.TOOLS ? "array" : "null");
				fields.putObject("report").put("type", kind == DecisionKind.REPORT ? "object" : "null");
				var information = fields.putObject("missing_information")
					.put("type", kind == DecisionKind.WAIT ? "array" : "null");
				if (kind == DecisionKind.WAIT) information.put("minItems", 1);
			}
		}
		return schema;
	}

	private static ObjectNode object(JsonMapper json) { return json.createObjectNode().put("type", "object").put("additionalProperties", false); }
	private static void requireAll(ObjectNode schema) {
		var required = schema.putArray("required");
		schema.path("properties").propertyNames().stream().sorted().forEach(required::add);
	}
	private static void array(ObjectNode properties, String name, String reference, int min, int max) {
		properties.putObject(name).put("type", "array").put("minItems", min).put("maxItems", max)
			.putObject("items").put("$ref", reference);
	}
}
