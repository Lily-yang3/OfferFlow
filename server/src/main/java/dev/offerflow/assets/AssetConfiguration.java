package dev.offerflow.assets;

import java.io.IOException;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.WebApplicationContext;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobWorker;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "offerflow.assets.enabled", havingValue = "true")
@EnableConfigurationProperties(AssetSettings.class)
public class AssetConfiguration {
	@Bean
	S3Client originalS3(AssetSettings settings) {
		return S3Client.builder().endpointOverride(settings.endpoint()).region(Region.US_EAST_1).forcePathStyle(true)
			.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(settings.accessKey(), settings.secretKey())))
			.httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(5)).socketTimeout(Duration.ofSeconds(60)))
			.overrideConfiguration(b -> b.apiCallTimeout(Duration.ofSeconds(120))
				.retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())).build();
	}
	@Bean
	AssetSpool assetSpool(AssetSettings settings, ApplicationContext context) throws IOException {
		return new AssetSpool(settings.spoolDirectory(), context instanceof WebApplicationContext ? "web" : "worker");
	}
	@Bean
	OriginalStore originalStore(S3Client originalS3, AssetSettings settings, AssetSpool spool,
			@org.springframework.beans.factory.annotation.Value("${offerflow.recovery.command:false}") boolean recovery,
			dev.offerflow.recovery.RecoveryJournal journal) {
		var store = new OriginalStore(originalS3, settings.bucket(), spool);
		if (!recovery) {
			journal.assertReady();
			store.checkBucket();
		}
		return store;
	}
	@Bean
	AssetTransfers assetTransfers(AssetService assets, AssetSpool spool, OriginalStore store) {
		return new AssetTransfers(assets, spool, store);
	}
	@Bean
	MediaInspector mediaInspector(AssetSettings settings, JsonMapper json) { return new MediaInspector(settings, json); }
	@Bean
	AssetHandlers assetHandlers(AssetService assets, OriginalStore store, MediaInspector inspector, JsonMapper json) {
		return new AssetHandlers(assets, store, inspector, json);
	}
	@Bean("asset.verify")
	JobWorker.Handler verifyOriginal(AssetHandlers handlers) { return handlers::verify; }
	@Bean("asset.cleanup")
	JobWorker.Handler cleanupOriginal(AssetHandlers handlers) { return handlers::cleanup; }
	@Bean(AssetService.PURGE_STEP)
	JobWorker.Handler purgeDerived(AssetHandlers handlers) { return handlers::purge; }
	@Bean(initMethod = "start", destroyMethod = "close")
	@ConditionalOnNotWebApplication
	@ConditionalOnProperty(name = "offerflow.recovery.command", havingValue = "false", matchIfMissing = true)
	AssetMaintenance assetMaintenance(AssetService assets) { return new AssetMaintenance(assets); }
}
