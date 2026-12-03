package dev.offerflow.evals;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.AssetSettings;

/** Test-only ownership checks. No application request can configure these resources. */
public final class EvaluationScope {
	private EvaluationScope() {}

	public static void database(JdbcTemplate db, String legacyPattern) {
		var actual = db.queryForObject("SELECT DATABASE()", String.class);
		var run = System.getenv("OFFERFLOW_EVAL_RUN_ID");
		var expected = run == null ? legacyPattern : "offerflow_eval_" + nonce();
		if (actual == null || !actual.matches(expected)) throw new IllegalStateException("Test database is outside its isolated scope");
	}

	public static String nonce() {
		var run = System.getenv("OFFERFLOW_EVAL_RUN_ID");
		if (run == null || !run.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
				|| !run.equals(System.getProperty("offerflow.eval.runId"))) {
			throw new IllegalStateException("A fresh matching runner nonce is required");
		}
		return run.replace("-", "").substring(0, 12);
	}

	public static void storage(AssetSettings settings) {
		var nonce = nonce();
		var endpoint = URI.create(System.getenv("OFFERFLOW_ASSETS_ENDPOINT"));
		if (!endpoint.equals(settings.endpoint()) || !"http".equals(endpoint.getScheme())
				|| !"127.0.0.1".equals(endpoint.getHost()) || endpoint.getPort() < 1024
				|| List.of(9007, 8101, 4187, 8087).contains(endpoint.getPort())
				|| !settings.bucket().equals("offerflow-eval-" + nonce) || !settings.workspaceId().equals(nonce)
				|| !settings.spoolDirectory().startsWith(Path.of(System.getenv("OFFERFLOW_EVAL_OUTPUT")).resolve("spool"))) {
			throw new IllegalStateException("Storage must belong to this fresh evaluation, not the shared preview");
		}
	}

	public static void rabbitPort(int port) {
		nonce();
		if (port < 1024 || List.of(56777, 8101, 4187, 8087).contains(port)
				|| port != Integer.parseInt(System.getenv("OFFERFLOW_RABBIT_PORT"))) {
			throw new IllegalStateException("A dedicated evaluation broker port is required");
		}
	}

	public static String container(String service, String context) throws Exception {
		nonce();
		if (!List.of("RABBIT", "STORAGE").contains(service)) throw new IllegalArgumentException("Unknown test substrate");
		var id = System.getenv("OFFERFLOW_EVAL_CONTAINER_" + service);
		if (id == null || !id.matches("[a-f0-9]{64}")) throw new IllegalStateException("A full owned container ID is required");
		var command = new ArrayList<>(List.of("docker", "--context", context, "inspect", id, "--format",
			"{{json .Config.Labels}}"));
		var process = new ProcessBuilder(command).redirectErrorStream(true).start();
		try {
			if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IllegalStateException("Ownership inspection timed out; retain resources");
			var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			if (process.exitValue() != 0) throw new IllegalStateException("Ownership inspection failed; retain resources");
			var labels = new JsonMapper().readTree(output);
			if (!System.getenv("OFFERFLOW_EVAL_RUN_ID").equals(labels.path("dev.offerflow.eval.run").asString())
					|| !service.toLowerCase(java.util.Locale.ROOT).equals(labels.path("dev.offerflow.eval.service").asString())) {
				throw new IllegalStateException("Container does not belong to this evaluation");
			}
			return id;
		} finally {
			if (process.isAlive()) {
				process.destroyForcibly();
				if (!process.waitFor(5, TimeUnit.SECONDS)) throw new IllegalStateException("Inspection client did not terminate");
			}
		}
	}
}
