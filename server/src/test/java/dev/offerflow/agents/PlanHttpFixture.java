package dev.offerflow.agents;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import dev.offerflow.assets.*;
import static org.mockito.Mockito.mock;

/** Production metadata/deletion controller; file transport is deliberately unavailable in this database fixture. */
@TestConfiguration(proxyBeanMethods = false)
class PlanHttpFixture {
	@Bean AssetController planAssetController(AssetService assets) {
		return new AssetController(assets, mock(AssetTransfers.class, invocation -> {
			throw new UnsupportedOperationException("This synthetic-source fixture does not test file transport");
		}));
	}
}
