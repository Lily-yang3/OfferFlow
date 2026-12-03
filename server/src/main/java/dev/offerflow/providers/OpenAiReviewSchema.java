package dev.offerflow.providers;

import java.util.List;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.agents.AgentRules;

final class OpenAiReviewSchema {
	private OpenAiReviewSchema() {}

	static void configure(ObjectNode request, JsonMapper json, boolean simulated) {
		var tools = request.putArray("tools");
		for (var name : AgentRules.TOOLS) {
			var tool = tools.addObject().put("type", "function").put("name", name).put("strict", true)
				.put("description", "Read-only, owner- and input-bound application operation. It cannot authorize or perform writes.");
			var parameters = object(json);
			tool.set("parameters", parameters);
			var properties = parameters.putObject("properties");
			switch (name) {
				case "get_case_context" -> { }
				case "search_evidence" -> {
					properties.putObject("query").put("type", "string").put("maxLength", 200);
					properties.putObject("per_source").put("type", "integer").put("minimum", 1).put("maximum", 3);
				}
				case "get_evidence_detail" -> {
					properties.putObject("evidence_id").put("type", "string");
					properties.putObject("revision_id").put("type", "string");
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
		request.put("parallel_tool_calls", false).put("tool_choice", "auto");
		var format = request.putObject("text").putObject("format").put("type", "json_schema")
			.put("name", "review_decision").put("strict", true);
		var schema = object(json);
		format.set("schema", schema);
		var properties = schema.putObject("properties");
		properties.putObject("kind").put("type", "string").putArray("enum").add("CONTINUE").add("WAIT").add("REPORT");
		properties.putObject("tools").put("type", "null");
		var reports = properties.putObject("report").putArray("anyOf");
		reports.addObject().put("type", "null");
		reports.addObject().put("$ref", "#/$defs/report");
		var missing = properties.putObject("missing_information");
		missing.putArray("type").add("array").add("null");
		missing.putObject("items").put("type", "string").put("maxLength", 500);
		missing.put("maxItems", 20);
		properties.putObject("summary").put("type", "string").put("maxLength", 500);
		requireAll(schema);

		var definitions = schema.putObject("$defs");
		var citation = object(json);
		var citationProperties = citation.putObject("properties");
		citationProperties.putObject("evidence_id").put("type", "string");
		citationProperties.putObject("revision_id").put("type", "string");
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
		reportProperties.putObject("model_version").put("type", "string").putArray("enum").add(OpenAiSettings.REVIEW_VERSION);
		reportProperties.putObject("simulated").put("type", "boolean").putArray("enum").add(simulated);
		for (var field : List.of("observations", "inferences", "recommendations")) {
			array(reportProperties, field, "#/$defs/statement", 1, field.equals("recommendations") ? 10 : 12);
		}
		reportProperties.putObject("missing_information").put("type", "array").put("maxItems", 20)
			.putObject("items").put("type", "string").put("maxLength", 500);
		array(reportProperties, "sources", "#/$defs/citation", 1, 20);
		requireAll(report);
		definitions.set("report", report);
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
