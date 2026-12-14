package gr.uoa.di.madgik.statstool.config;

import gr.uoa.di.madgik.statstool.repositories.datasource.StatsRoutingDatasource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

@Configuration
@EnableConfigurationProperties(DataSourceProperties.class)
@EnableTransactionManagement
@EnableJpaRepositories(basePackages = {"gr.uoa.di.madgik.statstool"})
public class DatasourceFactory {

    private static final String CONFIG_DB_ID = "config-db";
    private static final String CACHE_DB_ID  = "cache-db";
    private static final String LEGACY_CACHE_ID = "cache";
    private static final String HSQLDB_URL_PREFIX = "jdbc:hsqldb:";

    static final String CACHE_DB_EXAMPLE = String.join("\n",
        "spring:",
        "  datasources:",
        "    - id: cache-db",
        "      url: jdbc:postgresql://<host>:<port>/statstool?currentSchema=cache",
        "      driver-class-name: org.postgresql.Driver",
        "      username: statstool",
        "      password: <password>",
        "The cache schema must exist (CREATE SCHEMA cache); the cache tables are created at startup.");
    private final Logger log = LogManager.getLogger(this.getClass());

    /**
     * Dedicated datasource for config tables. Never goes through the routing datasource
     * to avoid a circular dependency at startup. Must be in spring.datasources with id="config-db".
     * Not created when the configuration is read from files.
     */
    @Bean("configDataSource")
    @Conditional(ConfigMode.Database.class)
    public DataSource configDataSource(DataSourceProperties props) {
        DataSourceProperty p = props.getDataSources().stream()
            .filter(ds -> CONFIG_DB_ID.equals(ds.getId()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(
                "Required datasource '" + CONFIG_DB_ID + "' not found in spring.datasources. " +
                "Add it to config/application.yml."));

        HikariDataSource ds = new HikariDataSource();
        ds.setPoolName("pool-config-db");
        ds.setJdbcUrl(p.getUrl());
        ds.setUsername(p.getUsername());
        ds.setPassword(p.getPassword());
        DynamicDataSourceRegistry.setDriverClass(ds, p);
        ds.setMaximumPoolSize(p.getMaxPoolSize() > 0 ? p.getMaxPoolSize() : 5);
        ds.setConnectionTimeout(p.getConnTimeoutMs() > 0 ? p.getConnTimeoutMs() : 20_000);
        log.info("Created config-db datasource: {}", p.getUrl());
        return ds;
    }

    /**
     * Dedicated datasource for cache tables (cache_entry, nl_sql_cache, nl_options_cache).
     * Never goes through the routing datasource. Must be in spring.datasources with id="cache-db".
     */
    @Bean("cacheDataSource")
    public DataSource cacheDataSource(DataSourceProperties props) {
        DataSourceProperty p = props.getDataSources().stream()
            .filter(ds -> CACHE_DB_ID.equals(ds.getId()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(
                "Required datasource '" + CACHE_DB_ID + "' not found in spring.datasources. " +
                "Add it to config/application.yml, e.g.:\n" + CACHE_DB_EXAMPLE));

        HikariDataSource ds = new HikariDataSource();
        ds.setPoolName("pool-cache-db");
        ds.setJdbcUrl(p.getUrl());
        ds.setUsername(p.getUsername());
        ds.setPassword(p.getPassword());
        DynamicDataSourceRegistry.setDriverClass(ds, p);
        ds.setMaximumPoolSize(p.getMaxPoolSize() > 0 ? p.getMaxPoolSize() : 10);
        ds.setConnectionTimeout(p.getConnTimeoutMs() > 0 ? p.getConnTimeoutMs() : 20_000);
        log.info("Created cache-db datasource: {}", p.getUrl());
        return ds;
    }

    /**
     * Primary routing datasource. YAML datasources (excluding config-db and cache-db) are registered
     * into the registry HERE — synchronously during bean creation — so they are available
     * before any @PostConstruct methods run on beans that use the routing datasource.
     * DB-sourced datasources are added later by DatasourceLoader.@PostConstruct.
     */
    @Bean("routingDataSource")
    @Primary
    public DataSource routingDataSource(DataSourceProperties props, DynamicDataSourceRegistry registry,
                                        Environment env) {
        if (ConfigMode.isFileMode(env)
                && props.getDataSources().stream().anyMatch(p -> CONFIG_DB_ID.equals(p.getId()))) {
            log.warn("Ignoring datasource '{}' in spring.datasources: the configuration is read from files ({}, {}).",
                CONFIG_DB_ID, ConfigMode.MAPPINGS_PATH, ConfigMode.NAMED_QUERIES_PATH);
        }

        List<DataSourceProperty> legacy = props.getDataSources().stream()
            .filter(DatasourceFactory::isLegacyCacheEntry)
            .toList();
        if (!legacy.isEmpty()) {
            handleLegacyCacheEntries(props, legacy);
        }

        // Register all YAML datasources except config-db, cache-db and legacy HSQLDB cache entries.
        props.getDataSources().stream()
            .filter(p -> !CONFIG_DB_ID.equals(p.getId()) && !CACHE_DB_ID.equals(p.getId()))
            .filter(p -> !isLegacyCacheEntry(p))
            .forEach(p -> {
                registry.register(p);
                log.info("Registered YAML datasource '{}'", p.getId());
            });

        StatsRoutingDatasource ds = new StatsRoutingDatasource(registry);
        // AbstractRoutingDataSource requires a non-null target map; we pass empty because
        // routing bypasses the resolved map via our overridden determineTargetDataSource().
        ds.setTargetDataSources(Collections.emptyMap());
        ds.afterPropertiesSet();
        return ds;
    }

    /** An entry from the HSQLDB file cache, replaced by the PostgreSQL 'cache-db' datasource. */
    static boolean isLegacyCacheEntry(DataSourceProperty p) {
        return LEGACY_CACHE_ID.equals(p.getId())
            || (p.getUrl() != null && p.getUrl().startsWith(HSQLDB_URL_PREFIX));
    }

    /**
     * Legacy entries are ignored with a warning when 'cache-db' is configured; otherwise startup
     * fails with the configuration to add.
     */
    private void handleLegacyCacheEntries(DataSourceProperties props, List<DataSourceProperty> legacy) {
        String ids = legacy.stream().map(p -> "'" + p.getId() + "'").collect(Collectors.joining(", "));
        boolean cacheDbConfigured = props.getDataSources().stream()
            .anyMatch(p -> CACHE_DB_ID.equals(p.getId()));
        if (cacheDbConfigured) {
            log.warn("Ignoring datasource(s) {} in spring.datasources: the HSQLDB cache was replaced " +
                "by the PostgreSQL '{}' datasource. Remove them from config/application.yml.", ids, CACHE_DB_ID);
            return;
        }
        throw new IllegalStateException(
            "Datasource(s) " + ids + " in spring.datasources configure the HSQLDB cache, which was " +
            "replaced by a PostgreSQL datasource with id '" + CACHE_DB_ID + "'. Remove them and add " +
            "to config/application.yml:\n" + CACHE_DB_EXAMPLE);
    }
}
