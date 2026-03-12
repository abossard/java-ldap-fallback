package com.example.ldap.unboundid;

import com.unboundid.ldap.sdk.*;
import com.unboundid.util.ssl.SSLUtil;
import com.unboundid.util.ssl.TrustAllTrustManager;

import javax.net.ssl.SSLSocketFactory;
import java.security.GeneralSecurityException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A reliable LDAP client that discovers Domain Controllers via DNS SRV records,
 * manages a connection pool with health checks, and automatically fails over
 * when a DC becomes unreachable.
 *
 * <p>Key features:
 * <ul>
 *   <li>DNS SRV discovery via {@code _ldap._tcp.<domain>} (RFC 2782)</li>
 *   <li>Connection pooling with configurable min/max size</li>
 *   <li>RootDSE health check on connection checkout</li>
 *   <li>Automatic retry of failed operations on fresh connections</li>
 *   <li>Support for StartTLS and LDAPS</li>
 * </ul>
 */
public class ReliableLdapClient implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ReliableLdapClient.class.getName());

    private final LDAPConnectionPool pool;
    private final String domain;

    /**
     * Creates a new ReliableLdapClient using system properties for configuration.
     * See README.md for the full list of supported properties.
     */
    public static ReliableLdapClient fromSystemProperties() throws LDAPException, GeneralSecurityException {
        String domain = requireProperty("ldap.domain");
        String bindDn = requireProperty("ldap.bindDn");
        String bindPassword = requireProperty("ldap.bindPassword");

        String srvRecord = System.getProperty("ldap.srvRecord", "_ldap._tcp." + domain);
        int poolMin = Integer.parseInt(System.getProperty("ldap.pool.minSize", "2"));
        int poolMax = Integer.parseInt(System.getProperty("ldap.pool.maxSize", "10"));
        long healthCheckIntervalMs = Long.parseLong(System.getProperty("ldap.pool.healthCheckIntervalMs", "60000"));
        boolean useStartTLS = Boolean.parseBoolean(System.getProperty("ldap.useStartTLS", "false"));
        boolean useLDAPS = Boolean.parseBoolean(System.getProperty("ldap.useLDAPS", "false"));
        int connectTimeoutMs = Integer.parseInt(System.getProperty("ldap.connectTimeoutMs", "5000"));
        int responseTimeoutMs = Integer.parseInt(System.getProperty("ldap.responseTimeoutMs", "10000"));

        return new ReliableLdapClient(
                domain, srvRecord, bindDn, bindPassword,
                poolMin, poolMax, healthCheckIntervalMs,
                useStartTLS, useLDAPS,
                connectTimeoutMs, responseTimeoutMs
        );
    }

    public ReliableLdapClient(
            String domain, String srvRecord,
            String bindDn, String bindPassword,
            int poolMin, int poolMax, long healthCheckIntervalMs,
            boolean useStartTLS, boolean useLDAPS,
            int connectTimeoutMs, int responseTimeoutMs
    ) throws LDAPException, GeneralSecurityException {

        this.domain = domain;

        // Connection options: timeouts
        LDAPConnectionOptions options = new LDAPConnectionOptions();
        options.setConnectTimeoutMillis(connectTimeoutMs);
        options.setResponseTimeoutMillis(responseTimeoutMs);
        options.setAbandonOnTimeout(true);
        options.setUseSynchronousMode(false);

        // SSL setup for LDAPS or StartTLS
        SSLSocketFactory sslSocketFactory = null;
        if (useLDAPS || useStartTLS) {
            // In production, replace TrustAllTrustManager with a proper trust store
            SSLUtil sslUtil = new SSLUtil(new TrustAllTrustManager());
            sslSocketFactory = sslUtil.createSSLSocketFactory();
        }

        // DNS SRV-based server discovery (RFC 2782)
        // The SDK queries DNS for the SRV record, sorts by priority/weight,
        // and tries servers in order until one responds.
        DNSSRVRecordServerSet serverSet;
        if (useLDAPS) {
            serverSet = new DNSSRVRecordServerSet(
                    srvRecord.replace("_ldap._tcp", "_ldaps._tcp"),
                    null, 0L, sslSocketFactory, options
            );
        } else {
            serverSet = new DNSSRVRecordServerSet(srvRecord, null, 0L, null, options);
        }

        // Bind request used for all pooled connections
        SimpleBindRequest bindRequest = new SimpleBindRequest(bindDn, bindPassword);

        // StartTLS post-connect processor (if not using LDAPS)
        PostConnectProcessor postConnect = null;
        if (useStartTLS && !useLDAPS) {
            postConnect = new StartTLSPostConnectProcessor(sslSocketFactory);
        }

        // Create the connection pool
        pool = new LDAPConnectionPool(serverSet, bindRequest, poolMin, poolMax, postConnect);
        pool.setMaxConnectionAgeMillis(300_000L); // 5 min max age — prevents sticky DC binding

        // Health check: probe the rootDSE entry to verify the DC is alive
        // Args: entryDN, maxResponseTimeMs, invokeOnCreate, invokeAfterAuth,
        //       invokeOnCheckout, invokeOnRelease, invokeForBackgroundChecks
        pool.setHealthCheck(
                new GetEntryLDAPConnectionPoolHealthCheck(
                        "",                     // rootDSE
                        responseTimeoutMs,      // max response time
                        true,                   // invoke on create
                        false,                  // invoke after auth
                        true,                   // invoke on checkout
                        false,                  // invoke on release
                        true                    // invoke for background checks
                )
        );
        pool.setHealthCheckIntervalMillis(healthCheckIntervalMs);

        // Retry operations that fail because the connection was broken
        pool.setRetryFailedOperationsDueToInvalidConnections(true);

        LOG.info("ReliableLdapClient initialized — SRV=" + srvRecord
                + ", pool=[" + poolMin + "," + poolMax + "]"
                + (useLDAPS ? ", LDAPS" : useStartTLS ? ", StartTLS" : ", plain"));
    }

    /**
     * Perform an LDAP search and return all matching entries.
     */
    public SearchResult search(String baseDn, SearchScope scope, String filter, String... attributes)
            throws LDAPSearchException {
        return pool.search(baseDn, scope, filter, attributes);
    }

    /**
     * Perform an LDAP search and return a single entry, or null if not found.
     */
    public SearchResultEntry searchForEntry(String baseDn, SearchScope scope, String filter, String... attributes)
            throws LDAPException {
        return pool.searchForEntry(baseDn, scope, filter, attributes);
    }

    /**
     * Get a raw connection from the pool for advanced operations.
     * The caller MUST return it via {@code releaseConnection()} or close it.
     */
    public LDAPConnection getConnection() throws LDAPException {
        return pool.getConnection();
    }

    /**
     * Return a connection to the pool.
     */
    public void releaseConnection(LDAPConnection conn) {
        pool.releaseConnection(conn);
    }

    /**
     * Get pool statistics for monitoring/diagnostics.
     */
    public LDAPConnectionPoolStatistics getPoolStatistics() {
        return pool.getConnectionPoolStatistics();
    }

    /**
     * Returns diagnostic information about the current pool state.
     */
    public String getDiagnostics() {
        LDAPConnectionPoolStatistics stats = pool.getConnectionPoolStatistics();
        StringBuilder sb = new StringBuilder();
        sb.append("=== LDAP Pool Diagnostics ===\n");
        sb.append("Domain:              ").append(domain).append("\n");
        sb.append("Available conns:     ").append(stats.getNumAvailableConnections()).append("\n");
        sb.append("Successful connects: ").append(stats.getNumSuccessfulConnectionAttempts()).append("\n");
        sb.append("Failed connects:     ").append(stats.getNumFailedConnectionAttempts()).append("\n");
        sb.append("Conns closed defunct:").append(stats.getNumConnectionsClosedDefunct()).append("\n");
        sb.append("Conns closed expired:").append(stats.getNumConnectionsClosedExpired()).append("\n");
        sb.append("Failed checkouts:    ").append(stats.getNumFailedCheckouts()).append("\n");
        sb.append("Successful checkouts:").append(stats.getNumSuccessfulCheckouts()).append("\n");

        // Show which server each active connection is talking to
        try {
            LDAPConnection conn = pool.getConnection();
            try {
                sb.append("Connected to DC:     ").append(conn.getConnectedAddress())
                        .append(":").append(conn.getConnectedPort()).append("\n");
            } finally {
                pool.releaseConnection(conn);
            }
        } catch (LDAPException e) {
            sb.append("Connected to DC:     <unable to determine>\n");
        }

        return sb.toString();
    }

    @Override
    public void close() {
        pool.close();
        LOG.info("ReliableLdapClient shut down — pool closed");
    }

    private static String requireProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Required system property '" + name + "' is not set. "
                    + "Pass it via -D" + name + "=<value>");
        }
        return value;
    }
}
