package com.yourcompany.couchbase;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.boomi.connector.api.ConnectorContext;
import com.boomi.connector.api.ConnectorException;
import com.boomi.util.LogUtil;
import com.couchbase.client.core.env.Authenticator;
import com.couchbase.client.core.env.PasswordAuthenticator;
import com.couchbase.client.core.env.TimeoutConfig;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.ClusterOptions;
import com.couchbase.client.java.env.ClusterEnvironment;

/**
 * Couchbase-specific pooling: one shared {@link Cluster} per distinct set of connection settings,
 * kept in the connector context cache so it is shared by every operation on the same connector.
 *
 * <p>The Couchbase SDK already multiplexes requests over its connections, so the pool holds whole
 * clusters rather than individual connections. A cluster is only shared between operations with
 * identical connection string, username, and password; a changed password gets a new cluster.
 */
final class ClusterPool {

    /** Key under which the pool is stored in the connector cache. */
    static final String CACHE_KEY = ClusterPool.class.getName();

    /** A cluster unused for longer than this is disconnected on the next pool access. */
    static final long IDLE_MILLIS = TimeUnit.MINUTES.toMillis(10);

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(15);
    private static final Logger LOG = LogUtil.getLogger(ClusterPool.class);

    private ClusterPool() {
    }

    /**
     * Returns the shared pool for this connector, creating it on first use. Returns null when the
     * context has no connector cache, in which case the caller should own its cluster privately.
     */
    @SuppressWarnings("unchecked")
    static ResourcePool<Cluster> forContext(ConnectorContext context) {
        ConcurrentMap<Object, Object> cache = context.getConnectorCache();
        if (cache == null) {
            return null;
        }
        ResourcePool<Cluster> fresh = new ResourcePool<>(ClusterPool::close, System::currentTimeMillis, IDLE_MILLIS);
        Object existing = cache.putIfAbsent(CACHE_KEY, fresh);
        return existing == null ? fresh : (ResourcePool<Cluster>) existing;
    }

    /**
     * Pool key: a SHA-256 hash of the connection settings. Hashing keeps the password out of the
     * key, and length prefixes keep values from running together.
     */
    static String keyFor(String connectionString, String username, String password) {
        return keyFor(connectionString, username, password, 0);
    }

    /**
     * Pool key that also includes the Key-Value timeout, because that timeout is set when the cluster
     * is opened. Operations with different timeouts therefore get separate clusters.
     */
    static String keyFor(String connectionString, String username, String password, int kvTimeoutSeconds) {
        String material = connectionString.length() + ":" + connectionString
                + username.length() + ":" + username
                + password.length() + ":" + password
                + ":kv=" + kvTimeoutSeconds;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available on this JVM", e);
        }
    }

    /**
     * Opens a cluster and waits until it is ready.
     *
     * @throws ConnectorException if the cluster cannot be reached or authenticated
     */
    static Cluster open(String connectionString, String username, String password) {
        return open(connectionString, username, password, 0);
    }

    /**
     * Opens a cluster whose Key-Value operations time out after {@code kvTimeoutSeconds}. A value of
     * 0 or less keeps the SDK default.
     *
     * @throws ConnectorException if the cluster cannot be reached or authenticated
     */
    static Cluster open(String connectionString, String username, String password, int kvTimeoutSeconds) {
        return open(connectionString, PasswordAuthenticator.create(username, password), kvTimeoutSeconds);
    }

    /**
     * Opens a cluster with any Couchbase authenticator, such as username and password or a client
     * certificate. Key-Value timeout behaves as in the password overload.
     *
     * @throws ConnectorException if the cluster cannot be reached or authenticated
     */
    static Cluster open(String connectionString, Authenticator authenticator, int kvTimeoutSeconds) {
        Cluster cluster = null;
        ClusterEnvironment environment = null;
        try {
            // Each cluster gets its own environment, so closing the cluster can shut the environment down too.
            ClusterEnvironment.Builder builder = ClusterEnvironment.builder();
            if (kvTimeoutSeconds > 0) {
                builder.timeoutConfig(TimeoutConfig.builder().kvTimeout(Duration.ofSeconds(kvTimeoutSeconds)));
            }
            environment = builder.build();
            cluster = Cluster.connect(connectionString,
                    ClusterOptions.clusterOptions(authenticator).environment(environment));
            cluster.waitUntilReady(READY_TIMEOUT);
            LOG.info("Opened a new Couchbase cluster connection");
            return cluster;
        } catch (RuntimeException e) {
            closeQuietly(cluster);
            if (cluster == null && environment != null) {
                shutdownQuietly(environment);
            }
            throw new ConnectorException("Could not connect to Couchbase: " + CouchbaseConnection.describe(e), e);
        }
    }

    /** Disconnects a cluster and shuts down its environment. Failures are logged, not thrown. */
    static void close(Cluster cluster) {
        closeQuietly(cluster);
    }

    private static void closeQuietly(Cluster cluster) {
        if (cluster == null) {
            return;
        }
        ClusterEnvironment environment = cluster.environment();
        try {
            cluster.disconnect();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Error while disconnecting from Couchbase: " + CouchbaseConnection.describe(e));
        }
        shutdownQuietly(environment);
    }

    private static void shutdownQuietly(ClusterEnvironment environment) {
        try {
            environment.shutdown();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Error while shutting down the Couchbase environment: " + CouchbaseConnection.describe(e));
        }
    }
}
