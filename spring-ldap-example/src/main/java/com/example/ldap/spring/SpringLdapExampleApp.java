package com.example.ldap.spring;

import org.springframework.ldap.core.AttributesMapper;
import org.springframework.ldap.core.LdapTemplate;

import javax.naming.NamingException;
import javax.naming.directory.SearchControls;
import java.util.List;

/**
 * Example application demonstrating Spring LDAP with DNS SRV-based DC discovery.
 *
 * <p>Usage:
 * <pre>
 * mvn exec:java -Dexec.mainClass="com.example.ldap.spring.SpringLdapExampleApp" \
 *   -Dldap.domain=example.com \
 *   -Dldap.bindDn="cn=svc-app,ou=Services,dc=example,dc=com" \
 *   -Dldap.bindPassword="secret" \
 *   -Dldap.baseDn="dc=example,dc=com"
 * </pre>
 */
public class SpringLdapExampleApp {

    public static void main(String[] args) {
        String domain = requireProperty("ldap.domain");
        String bindDn = requireProperty("ldap.bindDn");
        String bindPassword = requireProperty("ldap.bindPassword");
        String baseDn = System.getProperty("ldap.baseDn", "dc=example,dc=com");
        boolean useLdaps = Boolean.parseBoolean(System.getProperty("ldap.useLDAPS", "false"));
        long refreshInterval = Long.parseLong(System.getProperty("ldap.srvRefreshSeconds", "300"));

        String searchFilter = args.length > 0
                ? "(sAMAccountName=" + args[0] + ")"
                : "(objectClass=organizationalUnit)";

        System.out.println("╔══════════════════════════════════════════════════════╗");
        System.out.println("║  Spring LDAP + SRV Discovery — Example Application  ║");
        System.out.println("╚══════════════════════════════════════════════════════╝");
        System.out.println();

        // 1. Resolve SRV records and show what was found
        System.out.println("── DNS SRV Resolution ──");
        try {
            var records = SrvDnsResolver.resolveAsUrls(domain, useLdaps);
            System.out.println("Domain:  " + domain);
            System.out.println("Records: " + records.length + " DCs found");
            for (String url : records) {
                System.out.println("  → " + url);
            }
        } catch (NamingException e) {
            System.out.println("  (preview failed: " + e.getMessage() + ")");
        }
        System.out.println();

        // 2. Set up Spring LDAP with SRV-aware context source
        try (var contextSource = new SrvAwareLdapContextSource()) {
            contextSource.setDomain(domain);
            contextSource.setUseLdaps(useLdaps);
            contextSource.setUserDn(bindDn);
            contextSource.setPassword(bindPassword);
            contextSource.setBase(baseDn);
            contextSource.setRefreshIntervalSeconds(refreshInterval);
            contextSource.afterPropertiesSet();

            var ldapTemplate = new LdapTemplate(contextSource);

            // 3. Perform a sample search
            System.out.println("── LDAP Search ──");
            System.out.println("Base:   " + baseDn);
            System.out.println("Filter: " + searchFilter);
            System.out.println("─".repeat(50));

            SearchControls controls = new SearchControls();
            controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
            controls.setReturningAttributes(new String[]{"cn", "distinguishedName", "mail", "sAMAccountName"});
            controls.setCountLimit(10);

            List<String> results = ldapTemplate.search(
                    "",
                    searchFilter,
                    controls,
                    (AttributesMapper<String>) attrs -> {
                        var sb = new StringBuilder();
                        var dn = attrs.get("distinguishedName");
                        var cn = attrs.get("cn");
                        var mail = attrs.get("mail");
                        var sam = attrs.get("sAMAccountName");

                        if (dn != null) sb.append("DN: ").append(dn.get()).append("\n");
                        if (cn != null) sb.append("  cn:             ").append(cn.get()).append("\n");
                        if (sam != null) sb.append("  sAMAccountName: ").append(sam.get()).append("\n");
                        if (mail != null) sb.append("  mail:           ").append(mail.get()).append("\n");
                        return sb.toString();
                    }
            );

            System.out.println("Results: " + results.size() + " entries");
            System.out.println("─".repeat(50));
            results.forEach(System.out::println);

            System.out.println("── Done ──");

        } catch (Exception e) {
            System.err.println("ERROR: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static String requireProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Required system property '%s' is not set. Pass it via -D%s=<value>".formatted(name, name));
        }
        return value;
    }
}
