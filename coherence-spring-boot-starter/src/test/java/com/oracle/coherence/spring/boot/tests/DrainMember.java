/*
 * Copyright (c) 2026, Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at
 * https://oss.oracle.com/licenses/upl.
 */
package com.oracle.coherence.spring.boot.tests;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import com.oracle.coherence.spring.boot.autoconfigure.CoherenceAutoConfiguration;
import com.tangosol.net.Coherence;
import com.tangosol.net.DrainStatus;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.support.GenericApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Spring-managed storage member and independent peers for the shutdown test.
 */
public class DrainMember implements SmartLifecycle, DisposableBean {

	private static Path directory;

	private final Coherence member;

	private boolean running;

	DrainMember(Coherence member) {
		this.member = member;
	}

	public static void main(String[] args) throws Exception {
		directory = Path.of(args[1]);
		if (!"spring".equals(args[0])) {
			runPeer(args[0]);
			return;
		}

		var app = new SpringApplication(CoherenceAutoConfiguration.class);
		app.setWebApplicationType(WebApplicationType.NONE);
		app.addInitializers((context) -> ((GenericApplicationContext) context).registerBean(DrainMember.class));
		var context = app.run("--spring.config.location=classpath:/safe-drain/application.yaml");
		var member = context.getBean(Coherence.class);
		assertThat(member.getConfiguration().getDrainTimeout()).contains(Duration.ofSeconds(2));
		assertThat(member.getConfiguration().isShutdownHookEnabled()).isFalse();
		var map = member.getSession().<Integer, String>getMap("orders");
		for (int i = 0; i < 101; i++) {
			map.put(i, "order-" + i);
		}
		// The test administrator is independent of Spring's shutdown thread.
		Runtime.getRuntime().addShutdownHook(new Thread(() -> recover(member), "TestAdministrator"));
		System.exit(0);
	}

	private static void recover(Coherence member) {
		try {
			var cluster = member.getCluster();
			var local = cluster.getLocalMember();
			await().atMost(Duration.ofSeconds(45)).until(() -> local.getCurrentDrain()
					.map((drain) -> drain.getStatus().getState() == DrainStatus.State.TIMED_OUT).orElse(false));
			var drain = local.getCurrentDrain().orElseThrow();
			assertThat(member.isStarted()).isTrue();
			assertThat(member.getSession().getMap("orders").get(0)).isEqualTo("order-0");
			Files.createFile(directory.resolve("timed-out"));
			await().atMost(Duration.ofSeconds(60)).until(() -> cluster.getMemberSet().size() == 3);
			assertThat(drain.getStatus().getAttempt()).isEqualTo(1);
			var result = drain.resume(Duration.ofSeconds(45)).toCompletableFuture().get(50, TimeUnit.SECONDS);
			assertThat(result.isReadyToStop()).isTrue();
			assertThat(result.getAttempt()).isEqualTo(2);
			Files.createFile(directory.resolve("resumed"));
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static void runPeer(String role) throws Exception {
		var peer = Coherence.clusterMember().start().join();
		if ("first".equals(role)) {
			var map = peer.getSession().<Integer, String>getMap("orders");
			Files.createFile(directory.resolve("ready"));
			await().atMost(Duration.ofMinutes(3)).until(() -> Files.exists(directory.resolve("check")));
			await().atMost(Duration.ofSeconds(30)).until(() -> peer.getCluster().getMemberSet().size() == 2);
			for (int i = 0; i < 101; i++) {
				assertThat(map.get(i)).isEqualTo("order-" + i);
			}
			Files.createFile(directory.resolve("verified"));
		}
		peer.whenClosed().join();
	}

	@Override
	public void start() {
		this.running = true;
	}

	@Override
	public boolean isRunning() {
		return this.running;
	}

	@Override
	public void stop() {
		assertThat(this.member.isStarted()).isTrue();
		assertThat(this.member.getCluster().getLocalMember().getCurrentDrain()).isEmpty();
		this.running = false;
		mark("worker-stopped");
	}

	@Override
	public void destroy() {
		assertThat(this.member.isClosed()).isTrue();
		mark("destroyed");
	}

	private void mark(String name) {
		try {
			Files.createFile(directory.resolve(name));
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

}
