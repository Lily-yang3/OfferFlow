package dev.offerflow.providers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import dev.offerflow.providers.DmxApiSettings.Channel;
import dev.offerflow.providers.OpenAiSettings.Mode;

final class DmxApiCredentials {
	private static final Logger log = LoggerFactory.getLogger(DmxApiCredentials.class);
	private final DmxApiSettings settings;
	private final KeychainCredential keychain;
	DmxApiCredentials(DmxApiSettings settings, KeychainCredential keychain) {
		this.settings = settings; this.keychain = keychain;
	}

	String authorization(Channel channel, ProviderCall call) {
		settings.requireReady(channel);
		call.check();
		String credential;
		if (settings.mode() == Mode.LOOPBACK) credential = "dmxapi-local-synthetic-fixture-only";
		else {
			try { credential = keychain.read(settings.keychainReadApproved(), call); }
			catch (KeychainCredential.Failure unavailable) {
				log.atWarn().addKeyValue("event", "provider_credential_unavailable")
					.addKeyValue("reason", unavailable.reason()).log("Backend credential access failed; no request was sent.");
				throw new ProviderFailure(ProviderFailure.Problem.CREDENTIAL_UNAVAILABLE, 0L);
			}
		}
		call.check();
		return channel == Channel.REVIEW ? "Bearer " + credential : credential;
	}
}
