/*
 * Copyright (c) 2026, Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at
 * https://oss.oracle.com/licenses/upl.
 */
package com.oracle.coherence.spring.boot.tests;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Exercise Spring Boot's real JVM hook, including a failed drain and administrative recovery.
 */
class CoherenceDrainProcessTests {

	@TempDir(cleanup = CleanupMode.ON_SUCCESS)
	Path directory;

	private final String cluster = "SpringDrain-" + UUID.randomUUID();

	private final List<Process> children = new ArrayList<>();

	private int clusterPort;

	@Test
	void enforcesTheConfiguredDrainPolicyOnContextClose() throws Exception {
		try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			this.clusterPort = socket.getLocalPort();
		}
		try {
			Process first = launch("first");
			awaitMarker(first, "ready");
			Process target = launch("spring");
			awaitMarker(target, "timed-out");
			assertThat(this.directory.resolve("worker-stopped")).exists();
			assertThat(this.directory.resolve("destroyed")).doesNotExist();
			assertThat(target.isAlive()).isTrue();

			launch("second");
			assertThat(target.waitFor(90, TimeUnit.SECONDS)).as("See %s", this.directory).isTrue();
			assertThat(target.exitValue()).isZero();
			assertThat(this.directory.resolve("resumed")).exists();
			assertThat(this.directory.resolve("destroyed")).exists();
			Files.createFile(this.directory.resolve("check"));
			awaitMarker(first, "verified");
		}
		finally {
			this.children.stream().filter(Process::isAlive).forEach(Process::destroyForcibly);
			for (Process child : this.children) {
				child.waitFor(10, TimeUnit.SECONDS);
			}
		}
	}

	private Process launch(String role) throws Exception {
		String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-Xmx256m", "-cp", classpath, "-Dcoherence.cluster=" + this.cluster, "-Dcoherence.member=" + role,
				"-Dcoherence.clusterport=" + this.clusterPort,
				"-Dcoherence.wka=127.0.0.1", "-Dcoherence.localhost=127.0.0.1", "-Dcoherence.ttl=0",
				"-Djava.net.preferIPv4Stack=true", "-Dcoherence.cacheconfig=safe-drain/cache-config.xml",
				DrainMember.class.getName(), role, this.directory.toString());
		builder.environment().remove("COHERENCE_SERVER_DRAIN_TIMEOUT");
		Process child = builder.redirectErrorStream(true).redirectOutput(this.directory.resolve(role + ".log").toFile()).start();
		this.children.add(child);
		return child;
	}

	private void awaitMarker(Process child, String name) {
		Path file = this.directory.resolve(name);
		await().atMost(Duration.ofSeconds(90)).until(() -> Files.exists(file) || !child.isAlive());
		assertThat(file).as("See child logs in %s", this.directory).exists();
	}

}
