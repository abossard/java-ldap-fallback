package com.example.ldap.spring;

import org.springframework.ldap.core.support.LdapContextSource;

import javax.naming.NamingException;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A {@link LdapContextSource} that resolves LDAP server URLs from DNS SRV records
 * instead of requiring hardcoded server addresses.
 *
 * <p>On initialization, this class queries DNS for SRV records (e.g.
 * {@code _ldap._tcp.example.com}) using {@link SrvDnsResolver}, sorts them
 * per RFC 2782 (priority + weighted random), and feeds the resolved
 * {@code ldap://host:port} URLs into Spring LDAP's multi-URL failover.
 *
 * <p>Optionally refreshes the URL list periodically so the application
 * adapts when DCs are added, removed, or restarted.
 *
 * <h3>Usage</h3>
 * <pre>
 * var ctx = new SrvAwareLdapContextSource();
 * ctx.setDomain("example.com");
 * ctx.setUserDn("cn=svc-app,ou=Services,dc=example,dc=com");
 * ctx.setPassword("secret");
 * ctx.setBase("dc=example,dc=com");
 * ctx.setRefreshIntervalSeconds(300); // re-resolve every 5 min
 * ctx.afterPropertiesSet();
 * </pre>
 */
public class SrvAwareLdapContextSource extends LdapContextSource implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(SrvAwareLdapContextSource.class.getName());

    private String domain;
    private boolean useLdaps = false;
    private long refreshIntervalSeconds = 0; // 0 = no auto-refresh

    private ScheduledExecutorService scheduler;

    /** The AD domain for SRV lookup (e.g. {@code example.com}). */
    public void setDomain(String domain) {
        this.domain = domain;
    }

    public String getDomain() {
        return domain;
    }

    /** If true, queries {@code _ldaps._tcp} and generates {@code ldaps://} URLs. */
    public void setUseLdaps(boolean useLdaps) {
        this.useLdaps = useLdaps;
    }

    /**
     * Interval in seconds to re-resolve DNS SRV records. Set to 0 to disable (default).
     * A good production value is 300 (5 minutes).
     */
    public void setRefreshIntervalSeconds(long refreshIntervalSeconds) {
        this.refreshIntervalSeconds = refreshIntervalSeconds;
    }

    @Override
    public void afterPropertiesSet() {
        if (domain == null || domain.isBlank()) {
            throw new IllegalStateException(
                    "domain must be set (e.g. ctx.setDomain(\"example.com\"))");
        }

        resolveSrvAndApply();
        super.afterPropertiesSet();

        if (refreshIntervalSeconds > 0) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                var t = new Thread(r, "srv-refresh");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleAtFixedRate(
                    this::resolveSrvAndApply,
                    refreshIntervalSeconds, refreshIntervalSeconds, TimeUnit.SECONDS
            );
            LOG.info("SRV refresh scheduled every %d seconds".formatted(refreshIntervalSeconds));
        }
    }

    private void resolveSrvAndApply() {
        try {
            String[] urls = SrvDnsResolver.resolveAsUrls(domain, useLdaps);
            if (urls.length == 0) {
                LOG.warning("SRV resolution returned no records for domain: " + domain
                        + " — keeping existing URLs");
                return;
            }
            setUrls(urls);
            LOG.info("SRV-resolved LDAP URLs: " + Arrays.toString(urls));
        } catch (NamingException e) {
            LOG.log(Level.WARNING,
                    "Failed to resolve SRV records for domain: " + domain
                    + " — keeping existing URLs", e);
        }
    }

    @Override
    public void close() {
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdownNow();
            LOG.info("SRV refresh scheduler stopped");
        }
    }
}
