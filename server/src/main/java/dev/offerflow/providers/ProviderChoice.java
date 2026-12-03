package dev.offerflow.providers;

public enum ProviderChoice {
	DEMO, OPENAI;

	public static boolean acknowledged(ProviderChoice choice, Boolean demo, Boolean external) {
		return choice == OPENAI ? Boolean.TRUE.equals(external) && demo == null
			: Boolean.TRUE.equals(demo) && external == null;
	}
	public static boolean acknowledged(ProviderChoice choice, Boolean demo, Boolean external, ProviderConsent consent) {
		return acknowledged(choice, demo, external) && (choice == OPENAI ? consent != null : consent == null);
	}
}
