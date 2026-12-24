/*
 * Copyright (c) 2026, Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at
 * https://oss.oracle.com/licenses/upl.
 */
package com.oracle.coherence.spring.samples.drain;

import com.tangosol.net.Coherence;
import com.tangosol.net.DistributedCacheService;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Start a storage member, write orders on the departing member, or verify them after it exits.
 *
 * @author Coherence Spring contributors
 */
@SpringBootApplication
public class SafeDrainApplication {

	public static void main(String[] args) {
		try (var context = SpringApplication.run(SafeDrainApplication.class, args)) {
			var member = context.getBean(Coherence.class);
			var orders = member.getSession().<Integer, String>getCache("orders");
			var action = context.getEnvironment().getProperty("demo.action", "serve");
			switch (action) {
				case "serve" -> System.out.println("Storage member ready");
				case "write" -> {
					if (member.getConfiguration().getDrainTimeout().isEmpty()) {
						throw new IllegalStateException("Start the writer with --spring.profiles.active=drain");
					}
					if (!(orders.getCacheService() instanceof DistributedCacheService service)
							|| !service.isLocalStorageEnabled() || service.getOwnershipEnabledMembers().size() < 3) {
						throw new IllegalStateException("The writer and two peers must store orders");
					}
					for (int i = 0; i < 101; i++) {
						orders.put(i, "order-" + i);
					}
					System.out.println("Wrote 101 orders. Stop this member with Ctrl+C.");
				}
				case "verify" -> {
					for (int i = 0; i < 101; i++) {
						if (!("order-" + i).equals(orders.get(i))) {
							throw new IllegalStateException("Missing or incorrect order " + i);
						}
					}
					System.out.println("Verified all 101 orders");
					return;
				}
				default -> throw new IllegalArgumentException("Unknown demo.action " + action);
			}
			member.whenClosed().join();
		}
	}

}
