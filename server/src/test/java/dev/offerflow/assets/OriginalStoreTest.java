package dev.offerflow.assets;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OriginalStoreTest {
	@TempDir Path temp;

	@ParameterizedTest @ValueSource(booleans = {false, true})
	void boundedOriginalReadAbortsTheStreamAndRemovesItsSpoolOnDeadlineOrInterrupt(boolean interrupt) throws Exception {
		var s3 = mock(S3Client.class);
		var stream = new BlockedStream();
		var requested = new AtomicReference<GetObjectRequest>();
		when(s3.getObject(org.mockito.ArgumentMatchers.<Consumer<GetObjectRequest.Builder>>any())).thenAnswer(call -> {
			var builder = GetObjectRequest.builder();
			call.<Consumer<GetObjectRequest.Builder>>getArgument(0).accept(builder);
			requested.set(builder.build());
			return new ResponseInputStream<>(GetObjectResponse.builder().contentLength(100L).metadata(Map.of("sha256", "a".repeat(64))).build(),
				AbortableInputStream.create(stream, stream::abort));
		});
		try (var spool = new AssetSpool(temp.toRealPath(), "worker")) {
			var store = new OriginalStore(s3, "synthetic-owned-bucket", spool);
			var failure = new AtomicReference<Throwable>();
			var maximum = interrupt ? Duration.ofSeconds(5) : Duration.ofMillis(200);
			var thread = Thread.ofPlatform().name("synthetic-original-read").start(() -> {
				try (var file = store.verified(row(), maximum)) { failure.set(new AssertionError("An interrupted/stalled original cannot become usable")); }
				catch (Throwable rejected) { failure.set(rejected); }
			});
			assertThat(stream.started.await(5, TimeUnit.SECONDS)).isTrue();
			if (interrupt) thread.interrupt();
			thread.join(5000);
			if (thread.isAlive()) { stream.abort(); thread.join(1000); fail("Bounded original read did not stop"); }
			assertThat(failure.get()).isInstanceOf(IOException.class);
			assertThat(stream.aborted).isTrue();
			assertThat(requested.get().overrideConfiguration().orElseThrow().apiCallTimeout()).contains(maximum);
			try (var files = Files.newDirectoryStream(temp.resolve("worker"), "asset-*.bin")) { assertThat(files).isEmpty(); }
		}
	}

	private static AssetModels.Row row() {
		var owner = UUID.randomUUID(); var id = UUID.randomUUID(); var now = Instant.now();
		return new AssetModels.Row(id, owner, UUID.randomUUID(), UUID.randomUUID(), "synthetic.pdf", "application/pdf",
			AssetModels.Kind.PDF, 100, OriginalStore.objectKey(owner, id), AssetModels.UploadState.STORED, UUID.randomUUID(),
			"a".repeat(64), 100L, null, UUID.randomUUID(), null, null, 4, now, now, now.plusSeconds(60), null);
	}
	private static final class BlockedStream extends InputStream {
		final CountDownLatch started = new CountDownLatch(1);
		volatile boolean aborted;
		@Override public synchronized int read() throws IOException {
			started.countDown();
			var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
			while (!aborted && System.nanoTime() < until) {
				try { wait(50); }
				catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new IOException("Synthetic read interrupted", stopped); }
			}
			throw new IOException(aborted ? "Synthetic stream aborted" : "Test watchdog exceeded");
		}
		synchronized void abort() { aborted = true; notifyAll(); }
	}
}
