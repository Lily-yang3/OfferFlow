package dev.offerflow.assets;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import dev.offerflow.common.AppException;
import static org.assertj.core.api.Assertions.*;

class AssetSpoolTest {
	@TempDir Path temp;
	@BeforeEach void canonicalTemporaryDirectory() throws IOException { temp = temp.toRealPath(); }

	@Test void hashesCompleteBytesAndDeletesThePrivateFileWhenClosed() throws Exception {
		byte[] bytes = "synthetic bounded original".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		try (var spool = new AssetSpool(temp, "web")) {
			Path path;
			try (var file = spool.receive(new ByteArrayInputStream(bytes), bytes.length)) {
				path = file.path();
				assertThat(file.digest().sha256()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
				assertThat(Files.readAllBytes(path)).isEqualTo(bytes);
				assertThat(Files.getPosixFilePermissions(path)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
			}
			assertThat(path).doesNotExist();
		}
	}

	@Test void rejectsBothShortAndLongBodiesAndReleasesCapacityAfterFailure() throws Exception {
		try (var spool = new AssetSpool(temp, "web")) {
			for (var size : new int[]{2, 4}) {
				assertThatThrownBy(() -> spool.receive(new ByteArrayInputStream(new byte[size]), 3))
					.isInstanceOf(AssetSpool.LengthMismatch.class);
			}
			try (var one = spool.receive(new ByteArrayInputStream(new byte[3]), 3);
					var two = spool.receive(new ByteArrayInputStream(new byte[3]), 3)) {
				assertThatThrownBy(() -> spool.receive(new ByteArrayInputStream(new byte[3]), 3))
					.isInstanceOfSatisfying(AppException.class, failure -> assertThat(failure.code()).isEqualTo("ASSET_TRANSFER_BUSY"));
				assertThat(one.path()).exists(); assertThat(two.path()).exists();
			}
			try (var again = spool.receive(new ByteArrayInputStream(new byte[3]), 3)) { assertThat(again.digest().bytes()).isEqualTo(3); }
		}
	}

	@Test void aRestartCleansOnlyItsLockedRoleAndCannotReplaceAnActiveOwner() throws Exception {
		try (var spool = new AssetSpool(temp, "web")) {
			assertThatThrownBy(() -> new AssetSpool(temp, "web"))
				.isInstanceOf(java.nio.channels.OverlappingFileLockException.class);
			Files.writeString(temp.resolve("web/asset-orphan.bin"), "synthetic orphan");
			Files.writeString(temp.resolve("web/keep.txt"), "not a spool file");
			Files.createDirectories(temp.resolve("worker"));
			Files.writeString(temp.resolve("worker/asset-other.bin"), "another role");
		}
		try (var restarted = new AssetSpool(temp, "web")) {
			assertThat(temp.resolve("web/asset-orphan.bin")).doesNotExist();
			assertThat(temp.resolve("web/keep.txt")).exists();
			assertThat(temp.resolve("worker/asset-other.bin")).exists();
		}
	}

	@Test void doesNotFollowAnUnexpectedLinkDuringRestartCleanup() throws Exception {
		Files.createDirectories(temp.resolve("web"));
		var outside = temp.resolve("private-source");
		Files.writeString(outside, "do not remove");
		Files.createSymbolicLink(temp.resolve("web/asset-link.bin"), outside);
		assertThatThrownBy(() -> new AssetSpool(temp, "web")).isInstanceOf(IOException.class);
		assertThat(Files.readString(outside)).isEqualTo("do not remove");
	}

	@Test void enforcesElapsedTimeEvenWhenASlowBodyKeepsProducingBytes() throws Exception {
		var clock = new java.util.concurrent.atomic.AtomicLong();
		var body = new ByteArrayInputStream(new byte[8]) {
			@Override public synchronized int read(byte[] b, int off, int len) {
				clock.addAndGet(5);
				return super.read(b, off, Math.min(1, len));
			}
		};
		try (var spool = new AssetSpool(temp, "web", clock::get, 10)) {
			assertThatThrownBy(() -> spool.receive(body, 8)).isInstanceOf(AssetSpool.TransferTimeout.class);
			try (var files = Files.list(temp.resolve("web"))) {
				assertThat(files.map(path -> path.getFileName().toString())).containsExactly(".lock");
			}
		}
	}
}
