package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorContext;
import com.boomi.connector.util.ConnectorCache;
import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.PrivateKeyStore;
import com.boomi.connector.api.PublicKeyStore;
import com.boomi.connector.util.ConnectorCacheFactory;
import com.couchbase.client.core.env.Authenticator;
import com.couchbase.client.core.env.CertificateAuthenticator;
import com.couchbase.client.core.env.PasswordAuthenticator;
import com.couchbase.client.core.env.SecurityConfig;
import com.couchbase.client.core.env.SeedNode;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.ClusterOptions;
import com.couchbase.client.core.env.TimeoutConfig;
import com.couchbase.client.java.env.ClusterEnvironment;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Caches one pooled Couchbase {@link Cluster} per connection identity across
 * connector invocations within this Atom JVM.
 *
 * <p>Per {@code ConnectorCache}'s Javadoc (com.boomi.connector.util,
 * confirmed against the SDK 2.9.5 javadoc site) the base class has no
 * close()/eviction callback: if {@link #isValid()} later returns false, the
 * platform simply discards the reference on next {@link #getCache} lookup --
 * it does not call any shutdown hook on the discarded instance. A cached
 * object that holds live sockets (this one does) must therefore be
 * disconnected *explicitly*, which is what {@link #invalidate} does before
 * calling {@link ConnectorCache#clearCache}.
 *
 * <p>This is exactly the design constraint flagged in
 * docs/connector-deployment-research.md (repo root), section 4
 * ("Caveat for socket-holding objects"). It is safe here specifically
 * because these Atoms run with forked execution disabled and are
 * single-tenant (same doc, "Forked execution effect") -- the cache lives in
 * one long-running JVM instead of being re-created (and leaked) per forked
 * execution.
 */
final class CouchbaseClusterCache extends ConnectorCache<String> {

    private static final Logger LOG = Logger.getLogger(CouchbaseClusterCache.class.getName());

    private static final ConnectorCacheFactory<String, CouchbaseClusterCache, ConnectorContext> FACTORY =
            new ConnectorCacheFactory<String, CouchbaseClusterCache, ConnectorContext>() {
                @Override
                public CouchbaseClusterCache createCache(String key, ConnectorContext context) {
                    CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(context);

                    // A couchbases:// connection string asks for TLS, and the SDK
                    // refuses it ("scheme indicates a secure connection, but the
                    // pre-built ClusterEnvironment was not configured for TLS")
                    // unless the environment itself enables TLS. Plain couchbase://
                    // keeps the default, unencrypted environment.
                    ClusterEnvironment.Builder environmentBuilder = ClusterEnvironment.builder()
                            .timeoutConfig(TimeoutConfig.connectTimeout(config.connectTimeout()));
                    if (config.isTls()) {
                        SecurityConfig.Builder security = SecurityConfig.enableTls(true);
                        if (config.trustedCertificate() != null) {
                            security.trustManagerFactory(trustManagerFactory(config.trustedCertificate()));
                        }
                        environmentBuilder.securityConfig(security);
                    }
                    ClusterEnvironment environment = environmentBuilder.build();
                    Authenticator authenticator = config.isCertificate()
                            ? CertificateAuthenticator.fromKeyManagerFactory(
                                    () -> keyManagerFactory(config.clientCertificate()))
                            : PasswordAuthenticator.create(config.username(), config.password());
                    ClusterOptions options = ClusterOptions.clusterOptions(authenticator)
                            .environment(environment);

                    // Explicit seed nodes when a non-default KV/manager port is
                    // configured; otherwise the plain connection string, which is
                    // the normal path for a standard-port cluster or Capella.
                    // See CouchbaseConnectorConfig#seedNodes for why a connection
                    // string alone cannot express a custom manager port.
                    Set<SeedNode> seedNodes = config.seedNodes();
                    Cluster cluster;
                    if (seedNodes == null) {
                        LOG.info("Opening Couchbase cluster connection for " + config.connectionString());
                        cluster = Cluster.connect(config.connectionString(), options);
                    } else {
                        LOG.info("Opening Couchbase cluster connection for " + config.connectionString()
                                + " using explicit seed nodes " + seedNodes);
                        cluster = Cluster.connect(seedNodes, options);
                    }
                    return new CouchbaseClusterCache(key, cluster, environment);
                }
            };

    private final Cluster cluster;
    /** Builds the trust manager the SDK uses to check the server's certificate against the chosen CA. */
    private static TrustManagerFactory trustManagerFactory(PublicKeyStore store) {
        try {
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(store.getKeyStore());
            return factory;
        } catch (GeneralSecurityException e) {
            throw ConnectorError.step("INVALID_TRUSTED_CERTIFICATE",
                    "Could not read the Certificate: " + e.getMessage(), "trustedCertificate");
        }
    }

    /** Builds the key manager the SDK uses to present the client certificate during the TLS handshake. */
    private static KeyManagerFactory keyManagerFactory(PrivateKeyStore keyStore) {
        try {
            String password = keyStore.getPassword() == null ? "" : keyStore.getPassword();
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(keyStore.getKeyStore(), password.toCharArray());
            return factory;
        } catch (GeneralSecurityException e) {
            throw ConnectorError.step("INVALID_CLIENT_CERTIFICATE",
                    "Could not read the client certificate: " + e.getMessage(), "clientCertificate");
        }
    }

    private final ClusterEnvironment environment;
    private final AtomicBoolean disconnected = new AtomicBoolean(false);

    private CouchbaseClusterCache(String key, Cluster cluster, ClusterEnvironment environment) {
        super(key);
        this.cluster = cluster;
        this.environment = environment;
    }

    Cluster cluster() {
        return cluster;
    }

    @Override
    public boolean isValid() {
        return !disconnected.get();
    }

    /** Explicit disconnect -- see class Javadoc for why this cannot rely on an eviction callback. */
    private void disconnect() {
        if (disconnected.compareAndSet(false, true)) {
            try {
                cluster.disconnect(Duration.ofSeconds(10));
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Error disconnecting cached Couchbase cluster", e);
            } finally {
                try {
                    environment.shutdown(Duration.ofSeconds(10));
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "Error shutting down Couchbase ClusterEnvironment", e);
                }
            }
        }
    }

    static CouchbaseClusterCache getOrCreate(ConnectorContext context, CouchbaseConnectorConfig config) {
        return getCache(config.cacheKey(), context, FACTORY);
    }

    /**
     * Disconnects the cluster behind {@code config}'s cache key (if one was
     * ever created) and drops it from the context, so the *next*
     * {@link #getOrCreate} call opens a fresh connection. Call this after an
     * authentication failure that suggests rotated credentials, or from a
     * "Test Connection" retry.
     */
    static void invalidate(ConnectorContext context, CouchbaseConnectorConfig config) {
        CouchbaseClusterCache existing = getCache(config.cacheKey(), context, FACTORY);
        existing.disconnect();
        clearCache(config.cacheKey(), context);
    }
}
