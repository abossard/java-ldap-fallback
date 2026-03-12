# Reliable Java LDAP Client with DNS-Based DC Discovery

A lightweight, production-oriented Java example demonstrating how to build a **super-reliable LDAP client** that automatically discovers Active Directory Domain Controllers via DNS SRV records — eliminating the need for a dedicated load balancer.

## Problem

Many organizations use a third-party load balancer as the single entry point for Active Directory LDAP access. This approach has downsides:

- **Extra infrastructure** to maintain, patch, and troubleshoot
- **Licensing costs** for the load balancer product
- **Site-unawareness** — a centralized LB distributes to _all_ DCs regardless of network topology, which doesn't scale well across multiple AD sites
- **Single point of failure** — if the LB goes down, all LDAP-dependent apps break

Active Directory already provides built-in high availability through **multiple Domain Controllers** and **DNS SRV records**. Windows clients use the **DC Locator** process (DNS SRV lookup + LDAP ping) to find the best DC automatically. Java applications should do the same.

### What We Want

| ✅ Do | ❌ Don't |
|-------|---------|
| Discover DCs dynamically via DNS SRV | Hardcode a single DC address |
| Respect SRV priority & weight (RFC 2782) | Randomly pick any DC without checking |
| Health-check connections before use | Assume a DC is always reachable |
| Automatically fail over to next DC | Stay stuck on an unreachable DC |
| Allow DCs to be rebooted/patched anytime | Create long-lived sticky connections |
| Prefer site-local DCs when possible | Route cross-site blindly |

## How DNS SRV Discovery Works (Deep Dive)

### The Full Picture: From DNS to Connected DC

```mermaid
sequenceDiagram
    participant App as Java Application
    participant DNSSRV as DNSSRVRecordServerSet
    participant JNDI as JNDI DNS Provider<br/>(com.sun.jndi.dns)
    participant DNS as DNS Server
    participant DC1 as DC1 (priority=0)
    participant DC2 as DC2 (priority=0)
    participant DC3 as DC3 (priority=10)

    App->>DNSSRV: getConnection()
    DNSSRV->>JNDI: lookup("_ldap._tcp.example.com", "SRV")
    JNDI->>DNS: DNS SRV query
    DNS-->>JNDI: 3 SRV records
    JNDI-->>DNSSRV: raw records (priority, weight, port, host)

    Note over DNSSRV: Sort by priority (asc)<br/>then weighted random<br/>within same priority<br/>(RFC 2782)

    DNSSRV->>DC1: TCP connect + LDAP bind
    DC1--x DNSSRV: ❌ connection refused

    DNSSRV->>DC2: TCP connect + LDAP bind
    DC2-->>DNSSRV: ✅ connected

    Note over DNSSRV: Cache SRV records<br/>with TTL (default 1h)

    DNSSRV-->>App: LDAPConnection → DC2
```

### What `DNSSRVRecordServerSet` Does Internally

```mermaid
flowchart TB
    subgraph DNSSRVRecordServerSet["DNSSRVRecordServerSet (UnboundID)"]
        direction TB
        A["1. Build JNDI context<br/>factory = com.sun.jndi.dns.DnsContextFactory<br/>provider.url = providerURL (or 'dns:')"]
        B["2. Query DNS SRV record<br/>e.g. _ldap._tcp.example.com"]
        C["3. Parse SRV responses<br/>→ List of SrvRecord(priority, weight, port, host)"]
        D["4. Order per RFC 2782<br/>priority ascending, then<br/>weighted random within group"]
        E["5. Cache with TTL<br/>(default: 1 hour)"]
        F["6. Try each server in order:<br/>TCP connect → LDAP bind → health check"]
        G["7. Return first healthy connection"]

        A --> B --> C --> D --> E --> F --> G
    end

    style DNSSRVRecordServerSet fill:#f0f8ff,stroke:#336
```

### The `providerURL` Parameter Explained

**Short answer: `providerURL` is NOT the LDAP server — it tells JNDI which DNS server to query. You can absolutely use `DNSSRVRecordServerSet` purely SRV-based with no LDAP URL.**

```mermaid
flowchart LR
    subgraph "providerURL = what DNS to ask"
        DNS1["dns: (default)<br/>= use OS DNS config"]
        DNS2["dns://10.0.0.53<br/>= specific DNS server"]
        DNS3["dns://10.0.0.53 dns://10.0.0.54<br/>= multiple DNS servers"]
    end

    subgraph "recordName = what to ask for"
        SRV1["_ldap._tcp.example.com<br/>→ all DCs in domain"]
        SRV2["_ldap._tcp.Zurich._sites.dc._msdcs.example.com<br/>→ DCs in Zurich site only"]
        SRV3["_ldaps._tcp.example.com<br/>→ LDAPS-capable DCs"]
    end

    DNS1 --> SRV1
    DNS1 --> SRV2
    DNS2 --> SRV3

    style DNS1 fill:#e8f5e9
```

| Constructor parameter | What it does | Default | Required? |
|---|---|---|---|
| `recordName` | The DNS SRV record to query (e.g. `_ldap._tcp.example.com`) | `_ldap._tcp` | No (but you should set it) |
| `providerURL` | Which **DNS server** to use for the SRV lookup | `dns:` (= OS default) | **No** — `null` uses system DNS |
| `ttlMillis` | How long to cache the resolved server list | 3,600,000 (1 hour) | No |
| `socketFactory` | SSL socket factory for LDAPS connections | `null` (plain TCP) | No |
| `connectionOptions` | Timeouts, TCP settings for LDAP connections | SDK defaults | No |
| `bindRequest` | Credentials to authenticate after connecting | `null` (anonymous) | No |
| `postConnectProcessor` | E.g. `StartTLSPostConnectProcessor` | `null` | No |
| `jndiProperties` | Extra JNDI properties for DNS context | empty | No |

**Minimal usage — pure SRV, no hardcoded URL, no providerURL:**

```java
// This is all you need. providerURL defaults to "dns:" (= system DNS)
var serverSet = new DNSSRVRecordServerSet("_ldap._tcp.example.com");
LDAPConnection conn = serverSet.getConnection(); // discovers via DNS SRV
```

**With site-awareness:**

```java
// Prefer DCs in the "Zurich" AD site
var serverSet = new DNSSRVRecordServerSet(
    "_ldap._tcp.Zurich._sites.dc._msdcs.example.com");
```

**With custom DNS server (e.g. in Docker/K8s where OS DNS doesn't have AD records):**

```java
// Point to a specific DNS server that has the AD SRV records
var serverSet = new DNSSRVRecordServerSet(
    "_ldap._tcp.example.com",
    "dns://10.0.0.53",    // ← this is providerURL: the DNS server, NOT the LDAP server
    0L, null, null);
```

### Site-Aware SRV Record Names

```mermaid
flowchart TB
    subgraph "DNS SRV Record Hierarchy"
        A["_ldap._tcp.example.com<br/>All DCs in the domain<br/>(broadest)"]
        B["_ldap._tcp.dc._msdcs.example.com<br/>All DCs registered in AD DNS<br/>(standard AD format)"]
        C["_ldap._tcp.Zurich._sites.dc._msdcs.example.com<br/>Only DCs in Zurich site<br/>(site-filtered ✅)"]
        D["_ldap._tcp.gc._msdcs.example.com<br/>Global Catalog servers only<br/>(port 3268)"]
    end

    C -->|"fallback if<br/>no results"| B
    B -->|"fallback if<br/>no results"| A

    style C fill:#e8f5e9,stroke:#2e7d32
    style A fill:#fff3e0,stroke:#ef6c00
```

| SRV Record Pattern | Scope | When to use |
|---|---|---|
| `_ldap._tcp.<domain>` | All DCs | Simple setups, single site |
| `_ldap._tcp.dc._msdcs.<domain>` | All AD-registered DCs | Multi-site without site preference |
| `_ldap._tcp.<Site>._sites.dc._msdcs.<domain>` | **Site-local DCs only** | **Production multi-site (recommended)** |
| `_ldaps._tcp.<domain>` | All LDAPS-capable DCs | When using SSL/TLS |
| `_ldap._tcp.gc._msdcs.<forest>` | Global Catalog servers | Cross-domain forest searches |

## Architecture

```mermaid
flowchart LR
    App[Java Application]
    Pool[Connection Pool<br/>min=2, max=10]
    HC[Health Check<br/>rootDSE probe]
    SRV["DNS SRV Lookup<br/>_ldap._tcp.example.com"]
    DC1[DC1 — Site A<br/>priority=0, weight=100]
    DC2[DC2 — Site A<br/>priority=0, weight=100]
    DC3[DC3 — Site B<br/>priority=10, weight=100]

    App --> Pool
    Pool -- "on checkout" --> HC
    Pool -- "on create" --> SRV
    SRV --> DC1
    SRV --> DC2
    SRV --> DC3
    HC -. "unhealthy → evict & retry" .-> SRV
```

**Flow:**
1. `DNSSRVRecordServerSet` queries DNS for `_ldap._tcp.<domain>` SRV records
2. DCs are sorted by **priority** (lower = preferred) then selected by **weight** (probabilistic among same priority)
3. The `LDAPConnectionPool` creates connections to the best available DC
4. A `GetEntryLDAPConnectionPoolHealthCheck` probes the rootDSE on checkout
5. Failed connections are evicted; the pool automatically retries with the next DC from the SRV set
6. Operations that fail due to invalid connections are automatically retried on fresh connections

## Library Comparison

| Library | DNS SRV | Failover | Conn Pool | Health Check | DC Locator | Dependencies | Maturity |
|---------|:-------:|:--------:|:---------:|:------------:|:----------:|:------------:|:--------:|
| **[UnboundID LDAP SDK](https://ldap.com/unboundid-ldap-sdk-for-java/)** | ✅ RFC 2782 | ✅ ServerSet | ✅ Built-in | ✅ Extensible | ❌ | **Zero** (single JAR) | ⭐⭐⭐⭐⭐ |
| **[Ldaptive](https://www.ldaptive.org/)** | ✅ RFC 2782 | ✅ Built-in | ✅ Advanced | ✅ Validators | ❌ | Netty (optional) | ⭐⭐⭐⭐ |
| **[Apache Directory LDAP API](https://directory.apache.org/api/)** | ❌ | ⚠️ Manual | ⚠️ Basic | ❌ | ❌ | Minimal | ⭐⭐⭐⭐ |
| **[Spring LDAP](https://spring.io/projects/spring-ldap)** | ❌ | ⚠️ Multi-URL | ⚠️ Via Spring | ❌ | ❌ | Spring Framework | ⭐⭐⭐⭐ |
| **[michael-o DC Locator](https://github.com/michael-o/active-directory-dc-locator)** | ✅ | ✅ | ❌ (not a client) | ✅ LDAP Ping | ✅ Full | Minimal | ⭐⭐⭐ |

### Why UnboundID?

- **`DNSSRVRecordServerSet`** — purpose-built class that implements RFC 2782 SRV discovery with priority/weight selection
- **Zero external dependencies** — a single JAR, no transitive dependency conflicts
- **Battle-tested** — powers Ping Identity's commercial products at enterprise scale
- **Best documentation** — comprehensive Javadoc, getting-started guides, and community support
- **Extensible health checks** — plug in custom checks (rootDSE probe, `cn=monitor`, or your own logic)
- **Connection pool** with automatic retry on invalid connections

### When to Consider Alternatives

| If you need… | Consider |
|---|---|
| Full Windows DC Locator semantics (SRV + LDAP ping/CLDAP) | [michael-o DC Locator](https://github.com/michael-o/active-directory-dc-locator) + UnboundID |
| Reactive/async I/O (Netty-based) | [Ldaptive](https://www.ldaptive.org/) |
| Spring Boot integration with `LdapTemplate` | [Spring LDAP](https://spring.io/projects/spring-ldap) (but add SRV discovery yourself) |
| ApacheDS server-side integration | [Apache Directory LDAP API](https://directory.apache.org/api/) |

## Quick Start

### Prerequisites

- Java 21+ (LTS)
- Maven 3.6+
- DNS SRV records configured for your AD domain (e.g., `_ldap._tcp.example.com`)

### Build

```bash
mvn clean compile          # builds both modules
```

### Run Example 1 (UnboundID)

```bash
cd unboundid-example
mvn exec:java \
  -Dldap.domain=example.com \
  -Dldap.bindDn="cn=svc-account,ou=Services,dc=example,dc=com" \
  -Dldap.bindPassword="secret" \
  -Dldap.baseDn="dc=example,dc=com"
```

### Run Example 2 (Spring LDAP)

```bash
cd spring-ldap-example
mvn exec:java \
  -Dldap.domain=example.com \
  -Dldap.bindDn="cn=svc-account,ou=Services,dc=example,dc=com" \
  -Dldap.bindPassword="secret" \
  -Dldap.baseDn="dc=example,dc=com" \
  -Dldap.srvRefreshSeconds=300
```

### Configuration (System Properties)

| Property | Default | Description |
|----------|---------|-------------|
| `ldap.domain` | _(required)_ | AD domain for DNS SRV lookup (e.g., `example.com`) |
| `ldap.srvRecord` | `_ldap._tcp.<domain>` | Custom SRV record name |
| `ldap.bindDn` | _(required)_ | Bind DN for authentication |
| `ldap.bindPassword` | _(required)_ | Bind password |
| `ldap.baseDn` | _(required)_ | Base DN for searches |
| `ldap.pool.minSize` | `2` | Minimum connections in pool |
| `ldap.pool.maxSize` | `10` | Maximum connections in pool |
| `ldap.pool.healthCheckIntervalMs` | `60000` | Background health check interval (ms) |
| `ldap.useStartTLS` | `false` | Enable StartTLS on connections |
| `ldap.useLDAPS` | `false` | Use LDAPS (port 636) instead of LDAP (port 389) |
| `ldap.connectTimeoutMs` | `5000` | TCP connect timeout (ms) |
| `ldap.responseTimeoutMs` | `10000` | LDAP operation response timeout (ms) |

## Project Structure

```
java-ldap-fallback/
├── pom.xml                                      # Parent POM (multi-module)
├── README.md
│
├── unboundid-example/                           # Example 1: Pure UnboundID
│   ├── pom.xml                                  # Only depends on unboundid-ldapsdk
│   └── src/main/java/com/example/ldap/unboundid/
│       ├── ReliableLdapClient.java              # SRV discovery + pool + health + failover
│       └── ExampleApp.java                      # Demo app
│
├── spring-ldap-example/                         # Example 2: Spring LDAP + SRV
│   ├── pom.xml                                  # Only depends on spring-ldap-core
│   └── src/main/java/com/example/ldap/spring/
│       ├── SrvDnsResolver.java                  # DNS SRV resolver (JNDI, RFC 2782)
│       ├── SrvAwareLdapContextSource.java       # LdapContextSource + SRV
│       └── SpringLdapExampleApp.java            # Demo app
│
└── .temp/
    ├── notes.md                                 # Original discussion & research
    └── ldap-decision.drawio                     # Decision diagram
```

## Example 1: Pure UnboundID (ReliableLdapClient)

Uses UnboundID LDAP SDK exclusively — no Spring. Best for non-Spring applications or when you want full control over the connection lifecycle.

### How It Works (Code Walkthrough)

### 1. DNS SRV Discovery

```java
DNSSRVRecordServerSet serverSet = new DNSSRVRecordServerSet(
    "_ldap._tcp.example.com",  // SRV record name
    null,                       // no specific provider URL
    0L,                         // TTL override (0 = use DNS TTL)
    null,                       // no SSL socket factory (plain LDAP)
    connectionOptions           // timeout settings
);
```

The SDK queries DNS, parses SRV records, and sorts by priority/weight per RFC 2782.

### 2. Connection Pool with Health Checks

```java
LDAPConnectionPool pool = new LDAPConnectionPool(serverSet, bindRequest, 2, 10);
pool.setHealthCheck(new GetEntryLDAPConnectionPoolHealthCheck("", 5000L, false));
pool.setRetryFailedOperationsDueToInvalidConnections(true);
```

- Connections are validated by reading the rootDSE (`""` = root entry)
- Invalid connections are evicted and replaced automatically
- Failed operations are retried on a fresh connection

### 3. Automatic Failover

When a DC becomes unreachable:
1. The health check detects the broken connection on next checkout
2. The connection is evicted from the pool
3. A new connection is created via `DNSSRVRecordServerSet` (re-resolves DNS SRV)
4. The next-best DC (by priority/weight) is selected
5. The operation is retried transparently

## Example 2: Spring LDAP with SRV Discovery

Uses **Spring LDAP** (`LdapTemplate`) for LDAP operations, with a custom `SrvAwareLdapContextSource` that resolves server URLs from DNS SRV records. Best for Spring-based applications.

### Why a Bridge?

Spring LDAP has **no built-in SRV support** — `LdapContextSource` only accepts static URLs. UnboundID's `DNSSRVRecordServerSet` resolves SRV records internally, but its `SRVRecordSet` and `SRVRecord` classes are **package-private** — there's no public API to get the resolved host:port list without opening a connection.

Our solution: a lightweight `SrvDnsResolver` that does the same JNDI DNS query UnboundID uses internally, implements RFC 2782 priority/weight sorting, and feeds the resolved URLs into Spring LDAP's multi-URL failover.

```mermaid
flowchart LR
    App[Spring Application]
    LT[LdapTemplate]
    CTX[SrvAwareLdapContextSource]
    SRV["SrvDnsResolver<br/>JNDI DNS → SRV records"]
    DNS["DNS Server<br/>_ldap._tcp.example.com"]
    DC1[DC1:389]
    DC2[DC2:389]

    App --> LT --> CTX
    CTX -- "afterPropertiesSet()" --> SRV
    SRV -- "query SRV" --> DNS
    CTX -- "setUrls(ldap://dc1, ldap://dc2)" --> DC1
    CTX -. "failover" .-> DC2
```

### Components

| Class | Purpose |
|-------|---------|
| `SrvDnsResolver` | Resolves DNS SRV records via JNDI, returns `record SrvRecord(host, port, priority, weight)` ordered per RFC 2782 |
| `SrvAwareLdapContextSource` | Extends `LdapContextSource` — resolves SRV on init, optionally refreshes on a schedule |
| `SpringLdapExampleApp` | Runnable demo with `LdapTemplate` search |

### Run

```bash
cd spring-ldap-example
mvn exec:java \
  -Dldap.domain=example.com \
  -Dldap.bindDn="cn=svc-app,ou=Services,dc=example,dc=com" \
  -Dldap.bindPassword="secret" \
  -Dldap.baseDn="dc=example,dc=com" \
  -Dldap.srvRefreshSeconds=300
```

### Spring-Specific Configuration

| Property | Default | Description |
|----------|---------|-------------|
| `ldap.srvRefreshSeconds` | `300` | How often to re-resolve SRV records (0 = disable) |

All other properties from the [Configuration table](#configuration-system-properties) above also apply.

## ⚠️ How Spring LDAP Handles Multiple Server URLs (Source Code Analysis)

Understanding this is **critical** for reliable LDAP — Spring LDAP does NOT load-balance across servers.

### The Full Call Chain

```mermaid
sequenceDiagram
    participant App as LdapTemplate.search()
    participant Pool as PooledContextSource<br/>(Commons Pool2)
    participant Factory as DirContextPooledObjectFactory
    participant Ctx as LdapContextSource
    participant Abs as AbstractContextSource
    participant JNDI as new InitialLdapContext(env)
    participant JDK as com.sun.jndi.ldap<br/>.LdapCtxFactory

    App->>Pool: getReadOnlyContext()
    Pool->>Pool: keyedObjectPool.borrowObject(READ_ONLY)
    
    alt Pool has idle connection
        Pool-->>App: return cached DirContext
    else Pool needs new connection
        Pool->>Factory: create(READ_ONLY)
        Factory->>Ctx: contextSource.getReadOnlyContext()
        Ctx->>Abs: createContext(env)
        
        Note over Abs: env contains:<br/>PROVIDER_URL = "ldap://dc1:389/base ldap://dc2:389/base"<br/>(space-separated, built by assembleProviderUrlString)
        
        Abs->>JNDI: getDirContextInstance(env)
        Note over JNDI: LdapContextSource.java line 47:<br/>return new InitialLdapContext(environment, null)
        
        JNDI->>JDK: parse PROVIDER_URL, try URLs in order
        
        alt dc1 is reachable
            JDK-->>JNDI: TCP connect to dc1 ✅
            Note over JDK: STOPS HERE.<br/>dc2 is never tried.
        else dc1 is unreachable
            JDK->>JDK: TCP connect to dc1 ❌ timeout
            JDK-->>JNDI: TCP connect to dc2 ✅
        end
        
        JNDI-->>Factory: DirContext (connected to dc1)
        Factory->>Factory: wrap in FailureAwareProxy
        Factory-->>Pool: proxied DirContext
        Pool-->>App: DirContext → dc1
    end
```

### Why It Always Returns the Same Server — Proven in JDK Source Code

Here is the **exact chain** from your `LdapTemplate.search()` all the way down to the TCP connect, with links to every source file.

**Step 1: Spring calls `new InitialLdapContext(env, null)`**

Source: [`LdapContextSource.java`](https://github.com/spring-projects/spring-ldap/blob/main/core/src/main/java/org/springframework/ldap/core/support/LdapContextSource.java#L47) (Spring LDAP)

```java
// This is the ENTIRE class — it's tiny:
public class LdapContextSource extends AbstractContextSource {

    protected DirContext getDirContextInstance(Hashtable<String, Object> environment)
            throws NamingException {
        return new InitialLdapContext(environment, null);  // ← HERE
    }
}
```

`env` contains `Context.PROVIDER_URL = "ldap://dc1:389/base ldap://dc2:389/base"` (space-separated).

**Step 2: `InitialLdapContext` delegates to `LdapCtxFactory.getInitialContext()`**

Source: [`LdapCtxFactory.java:67-86`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/LdapCtxFactory.java#L67-L86) (OpenJDK)

```java
// com.sun.jndi.ldap.LdapCtxFactory (JDK internal)
public Context getInitialContext(Hashtable<?,?> envprops) throws NamingException {

    String providerUrl = (String) envprops.get(Context.PROVIDER_URL);

    // Split the space-separated URL string into an array
    String[] urls = LdapURL.fromList(providerUrl);
    //                      ^^^^^^^^ splits on SPACES

    // Try each URL until one works
    return getLdapCtxInstance(urls, envprops);
}
```

**Step 3: `LdapURL.fromList()` splits on spaces**

Source: [`LdapURL.java:190-200`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/LdapURL.java#L190-L200) (OpenJDK)

```java
// com.sun.jndi.ldap.LdapURL (JDK internal)
public static String[] fromList(String urlList) throws NamingException {
    String[] urls = new String[(urlList.length() + 1) / 2];
    int i = 0;
    StringTokenizer st = new StringTokenizer(urlList, " ");  // ← SPLIT ON SPACE

    while (st.hasMoreTokens()) {
        urls[i++] = validateURI(st.nextToken());
    }
    // ...
    return trimmed;
}
```

**Step 4: `getUsingURLs()` — the for-loop that tries first-to-last**

Source: [`LdapCtxFactory.java:214-228`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/LdapCtxFactory.java#L214-L228) (OpenJDK)

```java
// com.sun.jndi.ldap.LdapCtxFactory (JDK internal)
/*
 * Try each URL until one of them succeeds.
 * If all URLs fail, throw one of the exceptions arbitrarily.
 * Not pretty, but potentially more informative than returning null.
 */
private static DirContext getUsingURLs(String[] urls, Hashtable<?,?> env)
        throws NamingException {
    NamingException ex = null;
    for (String u : urls) {          // ← SEQUENTIAL, first to last
        try {
            return getUsingURL(u, env);   // ← RETURNS on first success
        } catch (AuthenticationException e) {
            throw e;                 // ← auth errors are NOT retried
        } catch (NamingException e) {
            ex = e;                  // ← connection failures → try next
        }
    }
    throw ex;  // all failed
}
```

**This is the proof.** The JDK comment literally says _"Try each URL until one of them succeeds."_ It's a simple for-loop that **returns on the first successful TCP connection**. No randomization. No round-robin.

**Step 5: `getUsingURL()` → `new LdapCtx()` — the actual TCP connect**

Source: [`LdapCtxFactory.java:194-210`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/LdapCtxFactory.java#L194-L210) (OpenJDK)

```java
private static LdapCtx getLdapCtxFromUrl(String domain, String url,
                                         LdapURL u, Hashtable<?,?> env)
        throws NamingException {
    String dn = u.getDN();
    String host = u.getHost();     // ← extracted from URL
    int port = u.getPort();         // ← extracted from URL
    LdapCtx ctx = new LdapCtx(dn, host, port, env, u.useSsl());
    //            ^^^^^^^^^^^ TCP connection happens HERE
    return ctx;
}
```

**Reachability is tested by attempting a TCP connection** inside `new LdapCtx(...)`. If the TCP connect times out or is refused, a `NamingException` (specifically `CommunicationException`) is thrown, and `getUsingURLs()` catches it and tries the next URL.

### Visual Summary

```mermaid
flowchart TB
    subgraph "Spring LDAP"
        A["LdapContextSource.getDirContextInstance(env)"] -->|"return new InitialLdapContext(env, null)"| B
    end
    
    subgraph "JDK — com.sun.jndi.ldap"
        B["LdapCtxFactory.getInitialContext(env)"]
        B -->|"LdapURL.fromList(providerUrl)"| C["Split on spaces:<br/>[ldap://dc1:389/base, ldap://dc2:389/base]"]
        C --> D["getUsingURLs(urls, env)"]
        D --> E{"for (String u : urls)"}
        E -->|"urls[0] = dc1"| F["getUsingURL(dc1) → new LdapCtx(dc1, 389)"]
        F -->|"TCP connect succeeds"| G["✅ return — DONE<br/>dc2 is NEVER tried"]
        F -->|"TCP connect fails"| H["catch NamingException"]
        H -->|"urls[1] = dc2"| I["getUsingURL(dc2) → new LdapCtx(dc2, 389)"]
        I -->|"TCP connect succeeds"| J["✅ return dc2"]
        I -->|"TCP connect fails"| K["❌ throw — all URLs exhausted"]
    end

    style G fill:#e8f5e9,stroke:#2e7d32
    style K fill:#ffebee,stroke:#c62828
```

### Source File Links

| File | Repository | What it does |
|---|---|---|
| [`LdapContextSource.java`](https://github.com/spring-projects/spring-ldap/blob/main/core/src/main/java/org/springframework/ldap/core/support/LdapContextSource.java) | [spring-projects/spring-ldap](https://github.com/spring-projects/spring-ldap) | `new InitialLdapContext(env, null)` |
| [`AbstractContextSource.java`](https://github.com/spring-projects/spring-ldap/blob/main/core/src/main/java/org/springframework/ldap/core/support/AbstractContextSource.java) | [spring-projects/spring-ldap](https://github.com/spring-projects/spring-ldap) | `assembleProviderUrlString()` — joins URLs with spaces |
| [`LdapCtxFactory.java`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/LdapCtxFactory.java) | [openjdk/jdk](https://github.com/openjdk/jdk) | `getUsingURLs()` — the for-loop that proves first-wins |
| [`LdapURL.java`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/LdapURL.java) | [openjdk/jdk](https://github.com/openjdk/jdk) | `fromList()` — splits PROVIDER_URL on spaces |
| [`Connection.java`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/Connection.java) | [openjdk/jdk](https://github.com/openjdk/jdk) | TCP socket connect + wraps ALL exceptions as `CommunicationException` |
| [`LdapCtx.java`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/LdapCtx.java) | [openjdk/jdk](https://github.com/openjdk/jdk) | Constructor calls `connect(false)` which creates `Connection` |

### Does Failover Work for TCP Errors? YES

The failover loop catches `NamingException`. TCP errors work because the JDK wraps **all** connection failures as `CommunicationException`, which extends `NamingException`:

```
IOException (ConnectException, SocketTimeoutException, etc.)
    → wrapped as CommunicationException    (in Connection.java, catch-all)
        → CommunicationException extends NamingException
            → caught by getUsingURLs() → tries next URL ✅
```

Source: [`Connection.java`](https://github.com/openjdk/jdk/blob/master/src/java.naming/share/classes/com/sun/jndi/ldap/Connection.java) — the `catch (Exception e)` block wraps everything as `CommunicationException`.

| Error | Triggers failover? |
|---|---|
| Connection refused | ✅ Yes |
| Connect timeout (host unreachable) | ✅ Yes |
| DNS resolution failed | ✅ Yes |
| SSL/TLS handshake failed | ✅ Yes |
| Wrong password (`AuthenticationException`) | ❌ No — thrown immediately, never retried |

> ⏱️ **Timeout cost:** if dc1 is black-holed (not refusing, just silent), you wait the full `connectTimeout` before failover to dc2.

### How `assembleProviderUrlString()` Builds the URL

```java
// AbstractContextSource.java:230-242
// Input: urls = ["ldap://dc1:389", "ldap://dc2:389"], base = "dc=example,dc=com"
// Output: "ldap://dc1:389/dc=example,dc=com ldap://dc2:389/dc=example,dc=com"

for (String ldapUrl : ldapUrls) {
    providerUrlBuffer.append(ldapUrl);    // "ldap://dc1:389"
    providerUrlBuffer.append("/");         // "ldap://dc1:389/"
    providerUrlBuffer.append(base);        // "ldap://dc1:389/dc=example,dc=com"
    providerUrlBuffer.append(' ');         // space = URL separator for JNDI
}
```

### What the Pool Does on Failure

```mermaid
flowchart TB
    A["App calls pool.borrowObject()"] --> B{Pool has idle connection?}
    B -->|Yes| C["Return cached DirContext<br/>(still connected to dc1)"]
    B -->|No| D["Factory.create() → new InitialLdapContext()<br/>JNDI picks dc1 (first URL)"]
    
    C --> E["App uses DirContext"]
    D --> E
    
    E --> F{Operation succeeds?}
    F -->|Yes| G["Return to pool<br/>(stays connected to dc1)"]
    F -->|No, CommunicationException| H["FailureAwareProxy marks hasFailed=true"]
    H --> I["Pool destroys this connection"]
    I --> J["Next borrow → Factory.create()<br/>JNDI tries dc1 again...<br/>if dc1 still down → falls back to dc2"]
    
    style H fill:#fee,stroke:#c00
    style J fill:#efe,stroke:#0a0
```

### Implications for SRV Discovery

| Scenario | Behavior |
|---|---|
| SRV returns `[dc1, dc2]` | All connections go to dc1 (first in list) |
| dc1 goes down | Existing connections fail → pool evicts → new connections fall back to dc2 |
| dc1 comes back up | New connections go to dc1 again (it's first in list) |
| SRV refresh changes order to `[dc2, dc1]` | **No effect on existing connections** — only new connections use new URLs |

### How Our `SrvDnsResolver` Helps

Our `SrvDnsResolver` performs **RFC 2782 weighted random** ordering within each priority group. This means:
- Each time `SrvAwareLdapContextSource` refreshes (every N seconds), the URL order is **re-randomized**
- When old connections are evicted and new ones are created, they pick a **different random first server**
- Over time across multiple app instances, load distributes roughly equally

This is the best you can get with Spring LDAP's JNDI-based architecture.

## Advanced: Adding DC Locator Semantics

For full Windows DC Locator compliance (DNS SRV + LDAP ping to verify DC suitability), you can combine UnboundID with [michael-o's DC Locator library](https://github.com/michael-o/active-directory-dc-locator):

```xml
<dependency>
    <groupId>net.sf.michael-o.active-directory</groupId>
    <artifactId>dc-locator-core</artifactId>
    <version>0.5.1</version>
</dependency>
```

This adds:
- **Site-awareness** — prefer `_ldap._tcp.<site>._sites.dc._msdcs.<domain>`
- **LDAP ping** — verify the DC is operational and supports the required capabilities
- **CLDAP probe** — lightweight UDP-based check before establishing a full TCP connection

## References

- [UnboundID LDAP SDK Documentation](https://docs.ldap.com/ldap-sdk/docs/index.html)
- [DNSSRVRecordServerSet Javadoc](https://docs.ldap.com/ldap-sdk/docs/javadoc/com/unboundid/ldap/sdk/DNSSRVRecordServerSet.html)
- [RFC 2782 — DNS SRV Records](https://datatracker.ietf.org/doc/html/rfc2782)
- [Microsoft DC Locator Process](https://learn.microsoft.com/en-us/troubleshoot/windows-server/windows-security/troubleshoot-domain-controller-location-issues)
- [michael-o DC Locator (Java)](https://github.com/michael-o/active-directory-dc-locator)
- [Ldaptive](https://www.ldaptive.org/)
- [DNS SRV Records for LDAP](https://ldap.com/dns-srv-records-for-ldap/)

## License

This example code is provided as-is for educational purposes.
