/*
 * Copyright (c) 2013, 2026, Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at
 * https://oss.oracle.com/licenses/upl.
 */
package com.oracle.coherence.spring;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.tangosol.coherence.config.Config;
import com.tangosol.net.Coherence;
import com.tangosol.net.NamedCache;
import jakarta.annotation.PreDestroy;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.SmartLifecycle;

/**
 * Starts and stops the Spring-owned {@link Coherence} instance. When a member
 * is configured to drain, the synchronous stop waits for evacuation and cleanup
 * before Spring destroys beans. A failed drain can require explicit recovery.
 *
 * @author Gunnar Hillert
 * @since 3.0
 */
public class CoherenceServer implements InitializingBean, SmartLifecycle, ApplicationContextAware {

	private static final Log logger = LogFactory.getLog(CoherenceServer.class);

	/**
	 * Default startup timeout in milliseconds.
	 */
	public static final long DEFAULT_STARTUP_TIMEOUT_MILLIS = 300_000;

	/**
	 * System property that overrides the startup timeout in milliseconds.
	 */
	public static final String STARTUP_TIMEOUT_SYSTEM_PROPERTY = "coherence.spring.server.startup-timeout-millis";

	/**
	 * The bean context.
	 */
	private ApplicationContext applicationContext;

	/**
	 * The {@link com.tangosol.net.Coherence} instance to run.
	 */
	private final Coherence coherence;

	private final boolean drainOnShutdown;

	private volatile boolean shutdownPending;

	/**
	 * {@link Coherence} startup timeout in milliseconds.
	 */
	private Duration startupTimeout = Duration.ofMillis(Config.getLong(STARTUP_TIMEOUT_SYSTEM_PROPERTY,
			DEFAULT_STARTUP_TIMEOUT_MILLIS));

	/**
	 * Create a {@link CoherenceServer}.
	 *
	 * @param coherence the {@link com.tangosol.net.Coherence} instance to run
	 */
	public CoherenceServer(Coherence coherence) {
		this.coherence = coherence;
		this.drainOnShutdown = drainsOnShutdown(coherence);
		if (this.drainOnShutdown && coherence.getConfiguration().isShutdownHookEnabled()) {
			throw new IllegalStateException("Use buildForManagedServer() to give Spring ownership of member drain");
		}
	}

	/**
	 * Create a {@link CoherenceServer} with a startup timeout.
	 *
	 * @param coherence the {@link com.tangosol.net.Coherence} instance to run
	 * @param startupTimeout specifies the time within which the Coherence instance
	 *        needs to start up. If not set defaults to {@value #DEFAULT_STARTUP_TIMEOUT_MILLIS}
	 *        or to what the system property {@value #STARTUP_TIMEOUT_SYSTEM_PROPERTY}
	 *        specifies
	 */
	public CoherenceServer(Coherence coherence, Duration startupTimeout) {
		this(coherence);
		this.startupTimeout = startupTimeout;
	}

	private static boolean drainsOnShutdown(Coherence coherence) {
		return coherence.getMode().isClusterMember() && coherence.getConfiguration().getDrainTimeout().isPresent();
	}

	@Override
	public int getPhase() {
		// Stop after request handling and other lifecycle components that use caches.
		return this.drainOnShutdown ? Integer.MIN_VALUE : SmartLifecycle.DEFAULT_PHASE;
	}

	@Override
	public void afterPropertiesSet() throws Exception {
		this.start();
	}

	public <K, V> NamedCache<K, V> getCache(String cacheName) {
		return this.coherence.getSession().getCache(cacheName);
	}

	public ApplicationContext getApplicationContext() {
		return this.applicationContext;
	}

	public Coherence getCoherence() {
		return this.coherence;
	}

	@Override
	public boolean isRunning() {
		return this.shutdownPending || (this.coherence != null && this.coherence.isStarted());
	}

	@Override
	public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
		this.applicationContext = applicationContext;
		// We need to ensure that the context is injected into the CoherenceContext to work around
		// any race where Spring may not yet have done this for us
		CoherenceContext.setApplicationContext(applicationContext);
	}

	@Override
	public void start() {
		this.shutdownPending = this.drainOnShutdown;
		if (this.coherence.isStarted()) {
			return;
		}
		try {
			this.coherence.start().get(this.startupTimeout.toMillis(), TimeUnit.MILLISECONDS);
		}
		catch (InterruptedException | ExecutionException | TimeoutException ex) {
			if (ex instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			stopAfterStartupFailure(ex);
			throw new IllegalStateException("Oracle Coherence did not start successfully within " + this.startupTimeout, ex);
		}
		catch (RuntimeException ex) {
			stopAfterStartupFailure(ex);
			throw ex;
		}
	}

	private void stopAfterStartupFailure(Exception failure) {
		// Failed bean initialization skips both lifecycle stop and bean destruction.
		if (this.shutdownPending) {
			try {
				stop();
			}
			catch (RuntimeException ex) {
				failure.addSuppressed(ex);
			}
		}
	}

	@Override
	public void stop() {
		if (logger.isInfoEnabled()) {
			logger.info("Stopping Coherence");
		}

		if (this.drainOnShutdown) {
			// Keep Spring's stop callback pending through recovery and shared cleanup.
			this.coherence.shutdownManaged();
			this.shutdownPending = false;
		}
		else if (Coherence.getInstances().stream().anyMatch(CoherenceServer::drainsOnShutdown)) {
			// Closing a client must not start or retry an unrelated member's drain.
			this.coherence.close();
		}
		else {
			Coherence.closeAll();
		}

		if (logger.isInfoEnabled()) {
			logger.info("Stopped Coherence");
		}
	}

	@PreDestroy
	void destroy() {
		// A failed context refresh can skip SmartLifecycle.stop().
		if (this.shutdownPending) {
			stop();
		}
	}

	public Duration getStartupTimeout() {
		return this.startupTimeout;
	}
}
