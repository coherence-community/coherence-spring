/*
 * Copyright (c) 2026, Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at
 * https://oss.oracle.com/licenses/upl.
 */
package com.oracle.coherence.spring.configuration;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.oracle.coherence.spring.CoherenceServer;
import com.oracle.coherence.spring.configuration.annotation.EnableCoherence;
import com.oracle.coherence.spring.configuration.session.ClientSessionConfigurationBean;
import com.oracle.coherence.spring.configuration.support.CoherenceInstanceType;
import com.oracle.coherence.spring.configuration.support.SpringSystemPropertyResolver;
import com.oracle.coherence.spring.event.CoherenceEventListenerCandidates;
import com.tangosol.net.Coherence;
import com.tangosol.net.CoherenceConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CoherenceDrainConfigurationTests {

	private static final String TIMEOUT = Coherence.PROP_DRAIN_TIMEOUT;

	private final GenericApplicationContext context = new GenericApplicationContext();

	private final DefaultCoherenceConfigurer configurer = new DefaultCoherenceConfigurer(this.context,
			new CoherenceEventListenerCandidates(Map.of()));

	@AfterEach
	void cleanUp() {
		if (this.configurer.getCoherence() != null) {
			this.configurer.getCoherence().close();
		}
		this.context.close();
		new SpringSystemPropertyResolver(new StandardEnvironment());
	}

	@Test
	void ordinaryShutdownRetainsTheDefaultPhase() {
		new SpringSystemPropertyResolver(new MockEnvironment());
		this.context.refresh();
		this.configurer.initialize();
		assertThat(this.configurer.getCoherenceServer().getPhase()).isEqualTo(SmartLifecycle.DEFAULT_PHASE);
	}

	@Test
	void snapshotsMemberPolicyBeforeStartup() {
		MockEnvironment environment = new MockEnvironment().withProperty(TIMEOUT, "2m");
		new SpringSystemPropertyResolver(environment, "previous.");
		new SpringSystemPropertyResolver(environment);
		this.context.refresh();
		this.configurer.initialize();
		environment.setProperty(TIMEOUT, "invalid");
		CoherenceConfiguration config = this.configurer.getCoherenceConfiguration();
		assertThat(this.configurer.getCoherence().getConfiguration()).isSameAs(config);
		assertThat(config.getDrainTimeout()).contains(Duration.ofMinutes(2));
		assertThat(config.isShutdownHookEnabled()).isFalse();
		assertThat(this.configurer.getCoherenceServer().getPhase()).isEqualTo(Integer.MIN_VALUE);
	}

	@Test
	void rejectsBadTimeoutBeforeRegisteringAMember() {
		new SpringSystemPropertyResolver(new MockEnvironment().withProperty(TIMEOUT, "invalid"));
		this.context.refresh();
		assertThatThrownBy(this.configurer::initialize).hasMessageContaining(TIMEOUT);
		assertThat(this.configurer.getCoherence()).isNull();
		assertThat(Coherence.getInstances()).isEmpty();
	}

	@Test
	void plainSpringReadsTheEnvironmentBeforeCreatingTheMember() {
		new SpringSystemPropertyResolver(new MockEnvironment());
		try (var application = new AnnotationConfigApplicationContext()) {
			application.setEnvironment(new MockEnvironment().withProperty(TIMEOUT, "invalid"));
			application.register(MemberConfiguration.class);
			assertThatThrownBy(application::refresh).hasStackTraceContaining(TIMEOUT);
			assertThat(Coherence.getInstances()).isEmpty();
		}
	}

	@Test
	void customServerRequiresSingleShutdownOwnership() {
		new SpringSystemPropertyResolver(new MockEnvironment());
		var config = CoherenceConfiguration.builder().named("custom").withDrainOnShutdown(Duration.ofSeconds(30)).build();
		try (Coherence member = Coherence.clusterMember(config)) {
			assertThatThrownBy(() -> new CoherenceServer(member)).isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("buildForManagedServer()");
		}
	}

	@Test
	void explicitClientIgnoresServerPolicy() {
		this.configurer.setCoherenceInstanceType(CoherenceInstanceType.CLIENT);
		verifyClient();
	}

	@Test
	void inferredClientIgnoresServerPolicy() {
		ClientSessionConfigurationBean session = new ClientSessionConfigurationBean();
		session.setName("default");
		this.context.getBeanFactory().registerSingleton("clientSession", session);
		verifyClient();
	}

	private void verifyClient() {
		new SpringSystemPropertyResolver(new MockEnvironment().withProperty(TIMEOUT, "invalid"));
		this.context.refresh();
		this.configurer.initialize();
		assertThat(this.configurer.getCoherence().getMode().isClusterMember()).isFalse();
		assertThat(this.configurer.getCoherenceConfiguration().getDrainTimeout()).isEmpty();
		assertThat(this.configurer.getCoherenceServer().getPhase()).isEqualTo(SmartLifecycle.DEFAULT_PHASE);
	}

	@Test
	void clientStopRespectsTheMemberShutdownPolicy() {
		configureMember();
		Coherence member = this.configurer.getCoherence();
		try (Coherence client = Coherence.client(CoherenceConfiguration.builder().named("client").build())) {
			new CoherenceServer(client).stop();
			assertThat(client.isClosed()).isTrue();
			assertThat(member.isClosed()).isFalse();
		}
	}

	@Test
	void memberStopRespectsTheConfiguredShutdownScope() {
		configureMember();
		try (Coherence client = Coherence.client(CoherenceConfiguration.builder().named("client").build())) {
			CoherenceServer server = this.configurer.getCoherenceServer();
			server.stop();
			server.stop();
			assertThat(server.getCoherence().isClosed()).isTrue();
			assertThat(client.isClosed()).isFalse();
		}
	}

	@Test
	void startupTimeoutPreservesTheCauseAndStopsManagedMembers() {
		Coherence member = mockMember();
		when(member.start()).thenReturn(new CompletableFuture<>());
		CoherenceServer server = new CoherenceServer(member, Duration.ofMillis(1));
		assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class)
				.hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
		verify(member).shutdownManaged();
		assertThat(server.isRunning()).isFalse();
	}

	@Test
	void failedRefreshCleansUpManagedMembersWhenSpringSkipsLifecycleStop() {
		Coherence member = mockMember();
		when(member.start()).thenReturn(CompletableFuture.completedFuture(member));
		try (var application = new AnnotationConfigApplicationContext()) {
			application.registerBean("server", CoherenceServer.class, () -> new CoherenceServer(member));
			application.registerBean("failure", Object.class, () -> {
				throw new IllegalStateException("later bean failed");
			}, (definition) -> definition.setDependsOn("server"));
			assertThatThrownBy(application::refresh).hasRootCauseMessage("later bean failed");
			verify(member).shutdownManaged();
		}
	}

	private void configureMember() {
		new SpringSystemPropertyResolver(new MockEnvironment().withProperty(TIMEOUT, "30s"));
		this.context.refresh();
		this.configurer.initialize();
	}

	private Coherence mockMember() {
		configureMember();
		Coherence member = mock(Coherence.class);
		when(member.getMode()).thenReturn(Coherence.Mode.ClusterMember);
		when(member.getConfiguration()).thenReturn(this.configurer.getCoherenceConfiguration());
		return member;
	}

	@EnableCoherence
	static class MemberConfiguration {
	}

}
