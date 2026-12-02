package dev.offerflow.assets;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ContentDisposition;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.assets.AssetModels.*;

@RestController
@Validated
@ConditionalOnProperty(name = "offerflow.assets.enabled", havingValue = "true")
@RequestMapping("/api/assets")
public class AssetController {
	private final AssetService assets;
	private final AssetTransfers transfers;
	public AssetController(AssetService assets, AssetTransfers transfers) { this.assets = assets; this.transfers = transfers; }

	@GetMapping
	Page<View> list(Authentication authentication, @RequestParam UUID application, @RequestParam UUID interview,
			@RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
		return assets.list(UserPrincipal.require(authentication).id(), application, interview, cursor, limit);
	}

	@PostMapping
	@ResponseStatus(org.springframework.http.HttpStatus.CREATED)
	View initialize(Authentication authentication, @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Initialize input) {
		return assets.initialize(UserPrincipal.require(authentication).id(), key, input);
	}

	@GetMapping("/{id}")
	View detail(Authentication authentication, @PathVariable UUID id) {
		return assets.get(UserPrincipal.require(authentication).id(), id);
	}

	@PutMapping(value = "/{id}/content", consumes = "application/octet-stream")
	View upload(Authentication authentication, @PathVariable UUID id, @RequestParam @Min(0) long version,
			HttpServletRequest request) throws IOException {
		return transfers.upload(UserPrincipal.require(authentication).id(), id, version, request.getInputStream());
	}

	@PostMapping("/{id}/recover-upload")
	View recover(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody VersionInput input) throws IOException {
		return transfers.recover(UserPrincipal.require(authentication).id(), id, input.version());
	}

	@PostMapping("/{id}/complete")
	View complete(Authentication authentication, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody VersionInput input) {
		return assets.complete(UserPrincipal.require(authentication).id(), id, key, input);
	}

	@PostMapping("/{id}/retry")
	View retry(Authentication authentication, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody VersionInput input) {
		return assets.retry(UserPrincipal.require(authentication).id(), id, key, input);
	}

	@PostMapping("/{id}/delete")
	View delete(Authentication authentication, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody VersionInput input) {
		return assets.delete(UserPrincipal.require(authentication).id(), id, key, input);
	}

	@GetMapping("/{id}/original")
	void original(Authentication authentication, @PathVariable UUID id, HttpServletResponse response) throws IOException {
		try (var download = transfers.download(UserPrincipal.require(authentication).id(), id)) {
			response.setHeader("Cache-Control", "no-store");
			response.setHeader("Content-Disposition", ContentDisposition.attachment()
				.filename(download.asset().fileName(), StandardCharsets.UTF_8).build().toString());
			response.setContentType(UploadPolicy.extension(download.asset().fileName()).contentType());
			response.setContentLengthLong(download.file().digest().bytes());
			java.nio.file.Files.copy(download.file().path(), response.getOutputStream());
		}
	}
}
