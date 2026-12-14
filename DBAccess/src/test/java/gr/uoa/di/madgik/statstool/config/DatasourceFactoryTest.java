package gr.uoa.di.madgik.statstool.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatasourceFactoryTest {

    private final DatasourceFactory factory = new DatasourceFactory();
    private final DynamicDataSourceRegistry registry = new DynamicDataSourceRegistry();

    @AfterEach
    void tearDown() {
        registry.getIds().forEach(registry::deregister);
    }

    private static DataSourceProperty ds(String id, String url, String driver) {
        DataSourceProperty p = new DataSourceProperty();
        p.setId(id);
        p.setUrl(url);
        p.setDriverClassName(driver);
        return p;
    }

    private static DataSourceProperty postgres(String id) {
        return ds(id, "jdbc:postgresql://localhost:5432/statstool", "org.postgresql.Driver");
    }

    private static DataSourceProperty hsqldb(String id) {
        return ds(id, "jdbc:hsqldb:file:/tmp/cache", "org.hsqldb.jdbcDriver");
    }

    @Test
    void legacyCacheEntryIsIgnoredWhenCacheDbIsConfigured() {
        DataSourceProperties props = new DataSourceProperties(List.of(
            postgres("config-db"), postgres("cache-db"), hsqldb("cache"), postgres("stats.public")));

        factory.routingDataSource(props, registry, new MockEnvironment());

        assertEquals(Set.of("stats.public"), registry.getIds());
    }

    @Test
    void legacyCacheEntryWithoutCacheDbFailsWithExample() {
        DataSourceProperties props = new DataSourceProperties(List.of(
            postgres("config-db"), hsqldb("cache")));

        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> factory.routingDataSource(props, registry, new MockEnvironment()));

        assertTrue(e.getMessage().contains("'cache'"), e.getMessage());
        assertTrue(e.getMessage().contains("id: cache-db"), e.getMessage());
        assertTrue(e.getMessage().contains("currentSchema=cache"), e.getMessage());
    }

    @Test
    void hsqldbUrlUnderAnotherIdIsTreatedAsLegacyCache() {
        DataSourceProperties props = new DataSourceProperties(List.of(
            postgres("config-db"), hsqldb("old-cache")));

        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> factory.routingDataSource(props, registry, new MockEnvironment()));

        assertTrue(e.getMessage().contains("'old-cache'"), e.getMessage());
    }

    @Test
    void missingCacheDbFailsWithExample() {
        DataSourceProperties props = new DataSourceProperties(List.of(postgres("config-db")));

        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> factory.cacheDataSource(props));

        assertTrue(e.getMessage().contains("currentSchema=cache"), e.getMessage());
    }
}
