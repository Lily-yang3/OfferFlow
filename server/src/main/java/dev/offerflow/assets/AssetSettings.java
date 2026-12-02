package dev.offerflow.assets;

import java.net.URI;
import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("offerflow.assets")
public record AssetSettings(URI endpoint, String bucket, String accessKey, String secretKey,
		Path spoolDirectory, String inspectorImage, String dockerContext, String workspaceId) {
	public AssetSettings {
		if (endpoint == null || !java.util.Set.of("http", "https").contains(endpoint.getScheme())
				|| endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null
				|| endpoint.getFragment() != null || !java.util.Set.of("", "/").contains(endpoint.getPath())
				|| bucket == null || !bucket.matches("[a-z0-9][a-z0-9-]{2,62}")
				|| accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()
				|| spoolDirectory == null || !spoolDirectory.isAbsolute()
				|| inspectorImage == null || !inspectorImage.matches("sha256:[0-9a-f]{64}")
				|| dockerContext == null || !dockerContext.matches("[a-zA-Z0-9_.-]{1,64}")
				|| workspaceId == null || !workspaceId.matches("[0-9a-f]{12}")) {
			throw new IllegalArgumentException("Asset storage requires explicit endpoint, private bucket, credentials, absolute spool directory and immutable inspector image.");
		}
	}

	@Override public String toString() { return "AssetSettings[private configuration]"; }
}
