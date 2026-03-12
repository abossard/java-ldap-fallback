package com.example.ldap.spring;

import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Resolves DNS SRV records for LDAP server discovery, implementing
 * RFC 2782 priority/weight ordering.
 *
 * <p>This uses the same JNDI DNS approach that UnboundID's
 * {@code DNSSRVRecordServerSet} uses internally — but exposes the
 * resolved host:port list so it can be fed into Spring LDAP's
 * {@code LdapContextSource.setUrls()}.
 *
 * @see <a href="https://datatracker.ietf.org/doc/html/rfc2782">RFC 2782</a>
 */
public final class SrvDnsResolver {

    private static final Logger LOG = Logger.getLogger(SrvDnsResolver.class.getName());
    private static final Random RANDOM = new Random();

    /**
     * A single DNS SRV record.
     *
     * @param host     target hostname
     * @param port     target port
     * @param priority lower value = higher priority (tried first)
     * @param weight   relative weight for load distribution among same-priority records
     */
    public record SrvRecord(String host, int port, int priority, int weight)
            implements Comparable<SrvRecord> {

        @Override
        public int compareTo(SrvRecord other) {
            return Integer.compare(this.priority, other.priority);
        }

        /** Returns {@code ldap://host:port} URL string. */
        public String toLdapUrl() {
            return "ldap://" + host + ":" + port;
        }

        /** Returns {@code ldaps://host:port} URL string. */
        public String toLdapsUrl() {
            return "ldaps://" + host + ":" + port;
        }
    }

    private SrvDnsResolver() {}

    /**
     * Resolves DNS SRV records for the given record name (e.g. {@code _ldap._tcp.example.com})
     * and returns them ordered per RFC 2782.
     *
     * @param srvRecordName the SRV record name to query
     * @return ordered list of SRV records (lowest priority first, weighted random within same priority)
     * @throws NamingException if DNS resolution fails
     */
    public static List<SrvRecord> resolve(String srvRecordName) throws NamingException {
        var env = new Hashtable<String, String>();
        env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");

        DirContext dnsCtx = new InitialDirContext(env);
        try {
            Attributes attrs = dnsCtx.getAttributes(srvRecordName, new String[]{"SRV"});
            Attribute srvAttr = attrs.get("SRV");
            if (srvAttr == null) {
                LOG.warning("No SRV records found for: " + srvRecordName);
                return List.of();
            }

            var records = new ArrayList<SrvRecord>();
            NamingEnumeration<?> enumeration = srvAttr.getAll();
            while (enumeration.hasMore()) {
                String value = (String) enumeration.next();
                parseSrvRecord(value).ifPresent(records::add);
            }

            var ordered = orderByRfc2782(records);
            LOG.info("Resolved %d SRV records for %s → %s".formatted(
                    ordered.size(), srvRecordName,
                    ordered.stream().map(r -> r.host + ":" + r.port).collect(Collectors.joining(", "))));
            return ordered;

        } finally {
            dnsCtx.close();
        }
    }

    /**
     * Convenience: resolves SRV records and returns them as an array of LDAP URLs.
     *
     * @param domain   AD domain (e.g. {@code example.com})
     * @param useLdaps if true, returns {@code ldaps://} URLs; otherwise {@code ldap://}
     * @return ordered array of LDAP URL strings
     * @throws NamingException if DNS resolution fails
     */
    public static String[] resolveAsUrls(String domain, boolean useLdaps) throws NamingException {
        String srvName = (useLdaps ? "_ldaps._tcp." : "_ldap._tcp.") + domain;
        var records = resolve(srvName);
        return records.stream()
                .map(r -> useLdaps ? r.toLdapsUrl() : r.toLdapUrl())
                .toArray(String[]::new);
    }

    /**
     * Parses a raw SRV record string in format: "priority weight port target."
     * Example: "0 100 389 dc1.example.com."
     */
    static Optional<SrvRecord> parseSrvRecord(String value) {
        try {
            String[] parts = value.trim().split("\\s+");
            if (parts.length < 4) return Optional.empty();

            int priority = Integer.parseInt(parts[0]);
            int weight = Integer.parseInt(parts[1]);
            int port = Integer.parseInt(parts[2]);
            String host = parts[3];
            // Remove trailing dot from DNS names
            if (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1);
            }
            return Optional.of(new SrvRecord(host, port, priority, weight));
        } catch (NumberFormatException e) {
            LOG.log(Level.WARNING, "Failed to parse SRV record: " + value, e);
            return Optional.empty();
        }
    }

    /**
     * Orders SRV records per RFC 2782:
     * <ol>
     *   <li>Group by priority (ascending — lowest priority value first)</li>
     *   <li>Within each priority group, select using weighted random order</li>
     * </ol>
     */
    static List<SrvRecord> orderByRfc2782(List<SrvRecord> records) {
        if (records.isEmpty()) return List.of();

        // Group by priority
        var byPriority = records.stream()
                .collect(Collectors.groupingBy(SrvRecord::priority, TreeMap::new, Collectors.toList()));

        var result = new ArrayList<SrvRecord>(records.size());
        for (var group : byPriority.values()) {
            result.addAll(weightedShuffle(group));
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * Weighted random selection within a priority group per RFC 2782 §Weight:
     * Records with weight 0 are placed at the end. Among non-zero weights,
     * pick randomly proportional to weight, remove, repeat.
     */
    private static List<SrvRecord> weightedShuffle(List<SrvRecord> group) {
        if (group.size() <= 1) return group;

        var remaining = new ArrayList<>(group);
        var result = new ArrayList<SrvRecord>(group.size());

        while (!remaining.isEmpty()) {
            int totalWeight = remaining.stream().mapToInt(SrvRecord::weight).sum();
            if (totalWeight == 0) {
                // All remaining have weight 0 — just add them in random order
                Collections.shuffle(remaining, RANDOM);
                result.addAll(remaining);
                break;
            }

            int target = RANDOM.nextInt(totalWeight) + 1;
            int running = 0;
            for (int i = 0; i < remaining.size(); i++) {
                running += remaining.get(i).weight();
                if (running >= target) {
                    result.add(remaining.remove(i));
                    break;
                }
            }
        }
        return result;
    }
}
