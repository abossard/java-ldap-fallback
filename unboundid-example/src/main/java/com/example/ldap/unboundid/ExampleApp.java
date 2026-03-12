package com.example.ldap.unboundid;

import com.unboundid.ldap.sdk.*;

/**
 * Example application demonstrating the ReliableLdapClient.
 *
 * <p>Usage:
 * <pre>
 * mvn exec:java -Dexec.mainClass="com.example.ldap.ExampleApp" \
 *   -Dldap.domain=example.com \
 *   -Dldap.bindDn="cn=svc-app,ou=Services,dc=example,dc=com" \
 *   -Dldap.bindPassword="secret" \
 *   -Dldap.baseDn="dc=example,dc=com"
 * </pre>
 */
public class ExampleApp {

    public static void main(String[] args) {
        String baseDn = System.getProperty("ldap.baseDn", "dc=example,dc=com");
        String searchFilter = args.length > 0
                ? "(sAMAccountName=" + args[0] + ")"
                : "(objectClass=organizationalUnit)";

        System.out.println("╔══════════════════════════════════════════════╗");
        System.out.println("║  Reliable LDAP Client — Example Application ║");
        System.out.println("╚══════════════════════════════════════════════╝");
        System.out.println();

        try (ReliableLdapClient client = ReliableLdapClient.fromSystemProperties()) {

            // Print connection diagnostics
            System.out.println(client.getDiagnostics());

            // Perform a sample search
            System.out.println("Search base:   " + baseDn);
            System.out.println("Search filter:  " + searchFilter);
            System.out.println("Search scope:   SUB");
            System.out.println("─".repeat(50));

            SearchResult result = client.search(
                    baseDn,
                    SearchScope.SUB,
                    searchFilter,
                    "cn", "distinguishedName", "description", "mail", "sAMAccountName"
            );

            System.out.println("Results:        " + result.getEntryCount() + " entries found");
            System.out.println("─".repeat(50));

            int shown = 0;
            for (SearchResultEntry entry : result.getSearchEntries()) {
                System.out.println("DN: " + entry.getDN());
                if (entry.hasAttribute("cn")) {
                    System.out.println("  cn:              " + entry.getAttributeValue("cn"));
                }
                if (entry.hasAttribute("sAMAccountName")) {
                    System.out.println("  sAMAccountName:  " + entry.getAttributeValue("sAMAccountName"));
                }
                if (entry.hasAttribute("mail")) {
                    System.out.println("  mail:            " + entry.getAttributeValue("mail"));
                }
                if (entry.hasAttribute("description")) {
                    System.out.println("  description:     " + entry.getAttributeValue("description"));
                }
                System.out.println();

                if (++shown >= 10) {
                    System.out.println("... (" + (result.getEntryCount() - shown) + " more entries not shown)");
                    break;
                }
            }

            // Print final pool diagnostics
            System.out.println("─".repeat(50));
            System.out.println(client.getDiagnostics());

        } catch (Exception e) {
            System.err.println("ERROR: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }
}
