package dev.offerflow.providers;

public enum ProviderChoice {
	DEMO("demo-agent-v1", "demo-v1", "DEMO_CREDIT"),
	OPENAI(OpenAiSettings.REVIEW_VERSION, OpenAiSettings.PARSE_VERSION, "USD"),
	DMXAPI(DmxApiSettings.REVIEW_VERSION, DmxApiSettings.PARSE_VERSION, "CNY"),
	LOCAL_ASR(null, LocalAsrSettings.VERSION, LocalAsrSettings.CURRENCY);

	private final String reviewVersion;
	private final String parseVersion;
	private final String currency;
	ProviderChoice(String reviewVersion, String parseVersion, String currency) {
		this.reviewVersion = reviewVersion; this.parseVersion = parseVersion; this.currency = currency;
	}
	public String reviewVersion() {
		if (reviewVersion == null) throw new dev.offerflow.common.AppException(org.springframework.http.HttpStatus.BAD_REQUEST,
			"UNSUPPORTED_REVIEW_PROVIDER", "本机语音识别不是文字复盘服务。");
		return reviewVersion;
	}
	public String parseVersion() { return parseVersion; }
	public String currency() { return currency; }
	public boolean protocol() { return this == OPENAI || this == DMXAPI; }
	public static ProviderChoice selected(ProviderChoice choice) { return choice == null ? DEMO : choice; }
	public static ProviderChoice review(String version) {
		for (var choice : values()) if (choice.reviewVersion != null && choice.reviewVersion.equals(version)) return choice;
		throw new IllegalStateException("Unsupported review provider");
	}
	public static ProviderChoice parsing(String version) {
		for (var choice : values()) if (choice.parseVersion.equals(version)) return choice;
		throw new IllegalStateException("Unsupported parsing provider");
	}

	public static boolean acknowledged(ProviderChoice choice, Boolean demo, Boolean external) {
		return selected(choice) != DEMO ? Boolean.TRUE.equals(external) && demo == null
			: Boolean.TRUE.equals(demo) && external == null;
	}
	public static boolean acknowledged(ProviderChoice choice, Boolean demo, Boolean external, ProviderConsent consent) {
		return selected(choice) != LOCAL_ASR && acknowledged(choice, demo, external)
			&& (selected(choice).protocol() ? consent != null : consent == null);
	}
}
