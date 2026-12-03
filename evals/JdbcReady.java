import java.sql.DriverManager;
import java.sql.SQLException;

/** Source-mode readiness check for the runner's newly created, disposable MySQL only. */
final class JdbcReady {
	public static void main(String[] args) throws Exception {
		var run = System.getenv("OFFERFLOW_EVAL_RUN_ID");
		if (run == null || !run.matches("[a-f0-9-]{36}")) throw new IllegalStateException("Missing run nonce");
		var schema = "offerflow_eval_" + run.replace("-", "").substring(0, 12);
		var port = Integer.parseInt(System.getenv("OFFERFLOW_EVAL_MYSQL_PORT"));
		if (port < 1024 || java.util.Set.of(33077, 8101, 4187, 8087).contains(port)) throw new IllegalStateException("Non-isolated MySQL port");
		var url = "jdbc:mysql://127.0.0.1:" + port + "/" + schema
			+ "?useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=1000&socketTimeout=1000";
		var deadline = System.nanoTime() + java.time.Duration.ofSeconds(100).toNanos();
		SQLException last = null;
		do {
			try (var connection = DriverManager.getConnection(url, "offerflow", System.getenv("OFFERFLOW_DB_PASSWORD"));
					var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT DATABASE(), VERSION()")) {
				if (!rows.next() || !schema.equals(rows.getString(1))) throw new IllegalStateException("Unexpected schema");
				System.out.println("{\"schema\":\"" + schema + "\",\"mysql_version\":\"" + rows.getString(2) + "\",\"authenticated\":true}");
				return;
			} catch (SQLException failure) {
				last = failure;
				System.err.println("Awaiting isolated MySQL readiness: SQLState=" + failure.getSQLState() + ", code=" + failure.getErrorCode());
				Thread.sleep(500);
			}
		} while (System.nanoTime() < deadline);
		throw new IllegalStateException("Isolated MySQL did not become ready", last);
	}
}
