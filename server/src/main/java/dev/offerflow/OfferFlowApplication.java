package dev.offerflow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class OfferFlowApplication {

	public static void main(String[] args) {
		if (args.length > 0 && args[0].equals("--worker")) {
			dev.offerflow.jobs.WorkerProcess.run(java.util.Arrays.copyOfRange(args, 1, args.length));
		} else if (args.length > 0 && args[0].equals("--recovery")) {
			dev.offerflow.recovery.RecoveryProcess.run(java.util.Arrays.copyOfRange(args, 1, args.length));
		} else {
			SpringApplication.run(OfferFlowApplication.class, args);
		}
	}

}
