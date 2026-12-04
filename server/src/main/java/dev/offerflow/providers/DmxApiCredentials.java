package dev.offerflow.providers;

import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import dev.offerflow.providers.DmxApiSettings.Channel;
import dev.offerflow.providers.OpenAiSettings.Mode;

final class DmxApiCredentials {
	private static final Logger log = LoggerFactory.getLogger(DmxApiCredentials.class);
	private final DmxApiSettings settings;
	private final KeychainCredential keychain;
	private final Supplier<String> environmentKey;
	DmxApiCredentials(DmxApiSettings settings, KeychainCredential keychain, Supplier<String> environmentKey) {
		this.settings = settings; this.keychain = keychain; this.environmentKey = environmentKey;
	}

	String authorization(Channel channel, ProviderCall call) {
		settings.requireReady(channel);
		call.check();
		String credential;
		if (settings.mode() == Mode.LOOPBACK) credential = "dmxapi-local-synthetic-fixture-only";
		else if (settings.credentialSource() == DmxApiSettings.CredentialSource.ENV) {
			try { credential = environmentKey.get(); }
			catch (RuntimeException unavailable) { throw unavailable("ENV_UNAVAILABLE"); }
			if (credential == null || credential.isEmpty()) throw unavailable("ENV_MISSING");
			if (!credential.matches("[A-Za-z0-9._~+/=-]{8,4096}")) throw unavailable("ENV_INVALID");
		} else if (settings.credentialSource() == DmxApiSettings.CredentialSource.KEYCHAIN) {
			try { credential = keychain.read(settings.keychainReadApproved(), call); }
			catch (KeychainCredential.Failure unavailable) {
				throw unavailable("KEYCHAIN_" + unavailable.reason().name());
			}
		} else throw unavailable("SOURCE_INVALID");
		call.check();
		return channel == Channel.REVIEW ? "Bearer " + credential : credential;
	}

	private ProviderFailure unavailable(String reason) {
		log.atWarn().addKeyValue("event", "provider_credential_unavailable")
			.addKeyValue("reason", reason).log("Backend credential access failed; no request was sent.");
		return new ProviderFailure(ProviderFailure.Problem.CREDENTIAL_UNAVAILABLE, 0L);
	}

	@Override public String toString() { return "DmxApiCredentials[credentials=REDACTED]"; }
}
