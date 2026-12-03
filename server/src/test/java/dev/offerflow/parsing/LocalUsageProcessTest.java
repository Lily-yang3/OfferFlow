package dev.offerflow.parsing;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import static org.assertj.core.api.Assertions.*;

class LocalUsageProcessTest {
	@TempDir Path directory;
	@Test void liveOsLockAndStillLivingProcessBothPreventRecovery() throws Exception {
		directory = directory.toRealPath();
		var process = new LocalUsageProcess(directory.toString(), JsonMapper.builder().build());
		var token = process.token();
		var observer = new LocalUsageProcess(directory.toString(), JsonMapper.builder().build());
		assertCode(() -> observer.terminated(token), "USAGE_PROCESS_ACTIVE");
		process.close();
		assertCode(() -> observer.terminated(token), "USAGE_PROCESS_ACTIVE");
	}
	@Test void symlinkedProofDirectoryIsNotTreatedAsTrustedStorage() throws Exception {
		var real = Files.createDirectory(directory.resolve("proofs")).toRealPath();
		var alias = Files.createSymbolicLink(directory.resolve("alias"), real);
		var process = new LocalUsageProcess(alias.toString(), JsonMapper.builder().build());
		assertThatExceptionOfType(IllegalStateException.class).isThrownBy(process::token)
			.withMessageContaining("new calls are refused");
	}
	@Test void missingTerminationProofNeverMakesAnUnknownInvocationFree() {
		var process = new LocalUsageProcess(directory.toString(), JsonMapper.builder().build());
		assertCode(() -> process.terminated(UUID.randomUUID()), "USAGE_TERMINATION_UNPROVEN");
	}
	private static void assertCode(Runnable action, String code) {
		assertThatExceptionOfType(AppException.class).isThrownBy(action::run).satisfies(error -> assertThat(error.code()).isEqualTo(code));
	}
}
