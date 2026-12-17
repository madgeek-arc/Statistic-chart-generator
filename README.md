# Statistic-chart-generator
A tool for the generation of various statistic charts.

  
## Deployment

### Prerequisites

- Docker and Docker Compose
- The application WAR built via `mvn clean package`

### Quick Start

1. **Create a `config/` directory** next to `docker-compose.yml` and place your `application.yml` inside it. This file is bind-mounted read-only into the container and must contain at minimum your datasource configuration. Example:

   ```yaml
   server:
     port: 8090                        # the port docker-compose.yml publishes
   spring:
     jpa:
       database-platform: org.hibernate.dialect.PostgreSQLDialect
     datasources:
       - id: config-db                 # profiles, mappings and named queries
         url: jdbc:postgresql://your-postgres-host:5432/statstool
         driver-class-name: org.postgresql.Driver
         username: statstool
         password: <password>
       - id: cache-db                  # cached query results
         url: jdbc:postgresql://your-postgres-host:5432/statstool?currentSchema=cache
         driver-class-name: org.postgresql.Driver
         username: statstool
         password: <password>
       - id: monitor.public            # data, one datasource per profile: <profile name>.public
         url: jdbc:postgresql://your-postgres-host:5432/monitor
         driver-class-name: org.postgresql.Driver
         username: <user>
         password: <password>
       - id: monitor_impala.public
         url: jdbc:hive2://your-impala-host:21050/monitor;auth=noSasl
         driver-class-name: org.apache.hive.jdbc.HiveDriver
         username:
         password:
   statstool:
     result_limit: 70                  # fields with more distinct values return only their count
   ```

   Create the tables of `config-db` and `cache-db` once with
   [`init.sql`](DBAccess/src/main/resources/db/init.sql); it expects a database user named `statstool`. `config-db` is not
   needed when the [configuration is read from files](#configuration-from-files).

2. **Start the stack:**

   ```bash
   docker compose up -d
   ```

   The app will be available at `http://localhost:8090`.

### Volumes

| Volume / Mount | Purpose |
|---|---|
| `./config` (bind, read-only) | External configuration (`application.yml`, `logback.xml`) |
| `./logs` (bind) | Application log files written by the app |
| `hsqldb-cache` (named) | Only used by images older than the PostgreSQL cache, see [Upgrading from the HSQLDB cache](DBAccess/docs/CacheLifecycle.md#upgrading-from-the-hsqldb-cache) |

### Building the image locally

```bash
mvn clean package
docker build -t statistic-chart-generator .
```

---

## Configuration from files

Profiles, mappings and named queries are read from the config database by default, or from files with
`statstool.config.source: file`. See [docs/Profiles.md](docs/Profiles.md#storage) for the rules and a complete example.

## Datasources without CTE support

A chart with several queries on the same datasource is normally sent as one SQL statement that merges them with `WITH`
(see [MergedQueries.md](DBAccess/docs/MergedQueries.md)). For a backend that can't run `WITH`, such as Elasticsearch SQL,
turn this off on its datasource:

```yaml
spring:
  datasources:
    - id: elastic.public
      url: jdbc:elastic://http://localhost:9200
      driver-class-name: gr.uoa.di.madgik.elastic.Driver
      supports-cte: false   # default: true
```

- The queries of a chart then run one by one. Charts with a single query are not affected.
- The smallest limit of the queries still applies to the chart as a whole. The queries run without
  their own limit and the chart is cut afterwards, so fields with many values return more rows than the chart shows.
- Named queries are sent as they are written, so those of such a datasource must not use `WITH` themselves.
- It can only be set in `application.yml`. Datasources stored in the config database (`statstool_datasource`) always count
  as supporting CTEs.

---

## Admin Tool
[Statistic-chart-generator-Admin](https://github.com/AthanSoulis/Statistic-chart-generator-Admin)

The tool responsible of giving the specifications for the generated statistic chart..


## Impala Compatibility Notes

### JDBC Driver

Impala is accessed via the **Apache Hive JDBC driver** (`org.apache.hive.jdbc.HiveDriver`), connecting over the HiveServer2 Thrift protocol. The Simba/Cloudera JDBC driver was evaluated but dropped due to incompatibility with CTEs and `?` parameter binding.

The driver is bundled as `hive-jdbc-4.0.1-standalone` (shaded into the DBAccess JAR). No separate driver installation is needed.

Connection URL format:
```
jdbc:hive2://<host>:<port>/<database>;auth=noSasl
```

- **Port**: typically `21050` (Impala HiveServer2)
- **`auth=noSasl`**: required to skip Kerberos negotiation when connecting without authentication

Example datasource configuration in `application.yml`:
```yaml
spring:
  datasources:
    - id: monitor_impala.public
      url: jdbc:hive2://your-impala-host:21050/monitor;auth=noSasl
      driver-class-name: org.apache.hive.jdbc.HiveDriver
      username:
      password:
```

### SQL Generation

This project’s SQL generator (module `DBAccess`) has been updated to be compatible with Apache Impala. Impala does not allow scalar subqueries in the `SELECT` list (and also not in `GROUP BY` or `ORDER BY`).

To comply with these restrictions, the SQL builder now:
- Avoids correlated scalar subqueries in `SELECT` for non-root fields.
- Builds per-related-path derived subqueries (or CTEs) that pre-aggregate by the join key.
- LEFT JOINs those derived subqueries to the root table and selects plain columns.

Benefits:
- Impala-compliant query blocks for projections, grouping, and ordering.
- Predictable performance with pre-aggregations instead of many scalar subqueries.

Implementation details:
- See `DBAccess/src/main/java/gr/uoa/di/madgik/statstool/mapping/SqlQueryTree.java` method `makeQuery(...)`.
- Non-root projections are grouped by their child-side join key and joined to the root as derived tables (aliases like `d1`, `d2`, ...).
- Inside each derived subquery, table aliases are deterministic numeric identifiers (`t1`, `t2`, `t3`, ...) along the join path. This avoids collisions (e.g., reusing the same short alias for multiple tables) and prevents accidentally using SQL/Impala reserved words as aliases (e.g., `to`).
- Root-level filters remain in the outer `WHERE`. Filters on related tables are handled via `EXISTS` correlated subqueries or placed inside derived subqueries when applicable.

Caveats:
- `COUNT(DISTINCT ...)` is kept within a single query block per derived table; multiple distinct counts may be split across multiple derived subqueries.
- Non-aggregated non-root fields are scalarized with `MIN(...)` in the derived subqueries to guarantee a single row per root key.
- When the outer query contains aggregates and also selects non-root, non-aggregated fields, those derived columns are emitted plainly and included in the outer `GROUP BY`. Any derived aggregated columns in that case are wrapped with `SUM(...)` at the outer level to remain aggregate-safe across joins.

Testing:
- See `DBAccess/src/test/java/gr/uoa/di/madgik/statstool/mapping/SqlQueryTreeTest.java` for Impala-oriented assertions verifying LEFT JOIN to derived subqueries instead of scalar subqueries, and aliasing behavior (`t1/t2/t3`) for multi-hop joins.
