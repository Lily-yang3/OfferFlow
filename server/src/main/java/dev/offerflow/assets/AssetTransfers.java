package dev.offerflow.assets;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import dev.offerflow.common.AppException;
import dev.offerflow.assets.AssetModels.*;

public final class AssetTransfers {
	private static final Logger log = LoggerFactory.getLogger(AssetTransfers.class);
	private final AssetService assets;
	private final AssetSpool spool;
	private final OriginalStore store;

	public AssetTransfers(AssetService assets, AssetSpool spool, OriginalStore store) {
		this.assets = assets; this.spool = spool; this.store = store;
	}

	public View upload(UUID owner, UUID id, long version, InputStream body) throws IOException {
		var row = assets.beginUpload(owner, id, version);
		AssetSpool.File file;
		try { file = spool.receive(body, row.expectedBytes()); }
		catch (AssetSpool.LengthMismatch failure) {
			assets.recordUploadFailure(owner, id, row.uploadToken(), UploadFailure.LENGTH_MISMATCH);
			throw new AppException(HttpStatus.BAD_REQUEST, "UPLOAD_LENGTH_MISMATCH", "实际文件长度与声明不一致，请删除此项后重新上传。");
		} catch (AssetSpool.TransferTimeout failure) {
			assets.recordUploadFailure(owner, id, row.uploadToken(), UploadFailure.READ_FAILED);
			throw new AppException(HttpStatus.REQUEST_TIMEOUT, "UPLOAD_TIMEOUT", "上传超时，原件未发送到存储。请删除此记录后重新上传。");
		} catch (AppException failure) {
			assets.recordUploadFailure(owner, id, row.uploadToken(), UploadFailure.READ_FAILED);
			if (failure.code().equals("ASSET_TRANSFER_BUSY")) {
				throw new AppException(HttpStatus.TOO_MANY_REQUESTS, failure.code(), "当前传输名额已用满，本次原件未发送到存储。请等待已有传输完成，删除此记录后重新上传。");
			}
			throw failure;
		} catch (IOException failure) {
			assets.recordUploadFailure(owner, id, row.uploadToken(), UploadFailure.READ_FAILED);
			throw failure;
		}
		try (file) {
			var staged = assets.stageUpload(owner, id, row.uploadToken(), file.digest());
			try { store.create(staged, file.path()); }
			catch (SdkException failure) {
				var rejected = failure instanceof S3Exception response && (response.statusCode() == 409 || response.statusCode() == 412);
				assets.recordUploadFailure(owner, id, row.uploadToken(), rejected ? UploadFailure.REMOTE_REJECTED : UploadFailure.REMOTE_UNKNOWN);
				throw unavailable(failure);
			}
			return assets.recordStored(owner, id, row.uploadToken(), file.digest());
		}
	}

	public View recover(UUID owner, UUID id, long version) throws IOException {
		var row = assets.recoverableUpload(owner, id, version);
		try (var file = store.verified(row)) {
			return assets.recordStored(owner, id, row.uploadToken(), file.digest());
		} catch (OriginalStore.ChangedOriginal missing) {
			throw new AppException(HttpStatus.CONFLICT, "UPLOAD_NOT_RECOVERED", "尚未找到同一份完整原件；请稍后核对，或删除此项后重新上传。");
		} catch (SdkException failure) { throw unavailable(failure); }
	}

	public record Download(Row asset, AssetSpool.File file) implements AutoCloseable {
		@Override public void close() throws IOException { file.close(); }
	}

	public Download download(UUID owner, UUID id) throws IOException {
		var row = assets.readableOriginal(owner, id);
		try {
			var file = store.verified(row);
			try {
				assets.readableOriginal(owner, id);
				return new Download(row, file);
			} catch (RuntimeException error) {
				file.close();
				throw error;
			}
		} catch (OriginalStore.ChangedOriginal changed) {
			throw new AppException(HttpStatus.CONFLICT, "ORIGINAL_CHANGED", "存储中的原件与已核验内容不一致，已阻止下载。");
		} catch (SdkException failure) { throw unavailable(failure); }
	}

	private static AppException unavailable(SdkException failure) {
		log.atWarn().addKeyValue("event", "asset_storage_unavailable")
			.addKeyValue("error_type", failure.getClass().getSimpleName()).log("Original transfer could not be confirmed");
		return new AppException(HttpStatus.SERVICE_UNAVAILABLE, "ASSET_STORAGE_UNAVAILABLE", "原件存储暂不可用。请保留此记录并刷新状态，不要反复发送同一文件。");
	}
}
