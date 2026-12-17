package gr.uoa.di.madgik.statstool.repositories;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import gr.uoa.di.madgik.statstool.config.ConfigMode;
import gr.uoa.di.madgik.statstool.config.DataSourceProperty;
import gr.uoa.di.madgik.statstool.mapping.domain.Mapping;
import gr.uoa.di.madgik.statstool.mapping.domain.MappingProfile;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads and writes dynamic configuration from the config-db datasource.
 * Uses its own JdbcTemplate so it never routes through StatsRoutingDatasource
 * — this avoids a circular dependency at startup.
 */
@Repository
@Conditional(ConfigMode.Database.class)
public class ConfigRepository implements ConfigSource {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Logger log = LogManager.getLogger(this.getClass());

    /**
     * Shared mappings (added after the first release; same statements in db/init.sql). A profile either points to a
     * row of statstool_mapping (mapping_name) or, for profiles not yet moved, keeps its own copy in mapping_content.
     */
    static final String[] MAPPING_DDL = {
        "CREATE TABLE IF NOT EXISTS statstool_mapping (" +
        "  name VARCHAR(100) PRIMARY KEY, description TEXT, content TEXT NOT NULL, updated_at TIMESTAMP DEFAULT NOW())",
        "ALTER TABLE statstool_mapping_profile ADD COLUMN IF NOT EXISTS mapping_name VARCHAR(100) REFERENCES statstool_mapping(name)",
        "ALTER TABLE statstool_mapping_profile ALTER COLUMN mapping_content DROP NOT NULL",
    };

    public ConfigRepository(@Qualifier("configDataSource") DataSource configDataSource, Environment env) {
        this.jdbc = new JdbcTemplate(configDataSource);
        log.info("Configuration source: database (config-db)");
        List<String> ignored = ConfigMode.ignoredPathKeys(env);
        if (!ignored.isEmpty()) {
            log.warn("'{}' is 'db'; ignoring {}. Set {}: file to read the configuration from those files.",
                ConfigMode.SOURCE, ignored, ConfigMode.SOURCE);
        }
        try {
            for (String ddl : MAPPING_DDL) jdbc.execute(ddl);
        } catch (Exception e) {
            log.error("Could not create statstool_mapping / mapping_name (run db/init.sql as the table owner)", e);
        }
    }

    // -------------------------------------------------------------------------
    // Datasources
    // -------------------------------------------------------------------------

    @Override
    public List<DataSourceProperty> loadDatasources() {
        return jdbc.query(
            "SELECT id, url, driver_class, username, password, max_pool_size, conn_timeout_ms, connection_init_sql " +
            "FROM statstool_datasource WHERE enabled = TRUE",
            (rs, row) -> {
                DataSourceProperty p = new DataSourceProperty();
                p.setId(rs.getString("id"));
                p.setUrl(rs.getString("url"));
                p.setDriverClassName(rs.getString("driver_class"));
                p.setUsername(rs.getString("username"));
                p.setPassword(rs.getString("password"));
                p.setMaxPoolSize(rs.getInt("max_pool_size"));
                p.setConnTimeoutMs(rs.getInt("conn_timeout_ms"));
                p.setConnectionInitSql(rs.getString("connection_init_sql"));
                return p;
            });
    }

    public void saveDatasource(DataSourceProperty p) {
        jdbc.update(
            "INSERT INTO statstool_datasource " +
            "(id, url, driver_class, username, password, max_pool_size, conn_timeout_ms, connection_init_sql, enabled, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, TRUE, NOW()) " +
            "ON CONFLICT (id) DO UPDATE SET " +
            "  url = EXCLUDED.url, driver_class = EXCLUDED.driver_class, " +
            "  username = EXCLUDED.username, password = EXCLUDED.password, " +
            "  max_pool_size = EXCLUDED.max_pool_size, conn_timeout_ms = EXCLUDED.conn_timeout_ms, " +
            "  connection_init_sql = EXCLUDED.connection_init_sql, " +
            "  enabled = TRUE, updated_at = NOW()",
            p.getId(), p.getUrl(), p.getDriverClassName(),
            p.getUsername(), p.getPassword(),
            p.getMaxPoolSize(), p.getConnTimeoutMs(), p.getConnectionInitSql());
    }

    public void deleteDatasource(String id) {
        jdbc.update("DELETE FROM statstool_datasource WHERE id = ?", id);
    }

    // -------------------------------------------------------------------------
    // Mapping profiles
    // -------------------------------------------------------------------------

    @Override
    public List<MappingProfile> loadProfiles() {
        return jdbc.query(
            "SELECT p.name, p.description, p.usage_hint, p.shareholders, p.complexity, p.is_primary, p.is_hidden, " +
            "p.mapping_name, COALESCE(m.content, p.mapping_content) AS content " +
            "FROM statstool_mapping_profile p LEFT JOIN statstool_mapping m ON m.name = p.mapping_name",
            (rs, row) -> {
                MappingProfile p = new MappingProfile();
                p.setName(rs.getString("name"));
                p.setDescription(rs.getString("description"));
                p.setUsage(rs.getString("usage_hint"));
                p.setMappingName(rs.getString("mapping_name"));
                try {
                    String shareholders = rs.getString("shareholders");
                    if (shareholders != null) {
                        p.setShareholders(objectMapper.readValue(shareholders,
                            new TypeReference<List<String>>() {}));
                    }
                    String mappingJson = rs.getString("content");
                    if (mappingJson != null) p.setContent(objectMapper.readValue(mappingJson, Mapping.class));
                } catch (Exception e) {
                    log.error("Failed to deserialize profile '{}'", rs.getString("name"), e);
                }
                p.setComplexity(rs.getInt("complexity"));
                p.setPrimary(rs.getBoolean("is_primary"));
                p.setHidden(rs.getBoolean("is_hidden"));
                return p;
            });
    }

    public void saveProfile(MappingProfile p) {
        try {
            String shareholders = p.getShareholders() != null
                ? objectMapper.writeValueAsString(p.getShareholders()) : "[]";
            // A profile that points to a shared mapping keeps no copy of its own.
            String mappingJson = p.getMappingName() != null ? null : objectMapper.writeValueAsString(p.getContent());
            jdbc.update(
                "INSERT INTO statstool_mapping_profile " +
                "(name, description, usage_hint, shareholders, complexity, is_primary, is_hidden, mapping_name, mapping_content, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW()) " +
                "ON CONFLICT (name) DO UPDATE SET " +
                "  description = EXCLUDED.description, usage_hint = EXCLUDED.usage_hint, " +
                "  shareholders = EXCLUDED.shareholders, complexity = EXCLUDED.complexity, " +
                "  is_primary = EXCLUDED.is_primary, is_hidden = EXCLUDED.is_hidden, " +
                "  mapping_name = EXCLUDED.mapping_name, mapping_content = EXCLUDED.mapping_content, updated_at = NOW()",
                p.getName(), p.getDescription(), p.getUsage(),
                shareholders, p.getComplexity(), p.isPrimary(), p.isHidden(),
                p.getMappingName(), mappingJson);
        } catch (Exception e) {
            throw new RuntimeException("Failed to save profile '" + p.getName() + "'", e);
        }
    }

    public void deleteProfile(String name) {
        jdbc.update("DELETE FROM statstool_mapping_profile WHERE name = ?", name);
    }

    // -------------------------------------------------------------------------
    // Shared mappings
    // -------------------------------------------------------------------------

    @Override
    public List<StoredMapping> loadMappings() {
        return jdbc.query(
            "SELECT m.name, m.description, " +
            "ARRAY(SELECT p.name FROM statstool_mapping_profile p WHERE p.mapping_name = m.name ORDER BY p.name) AS profiles " +
            "FROM statstool_mapping m ORDER BY m.name",
            (rs, row) -> new StoredMapping(rs.getString("name"), rs.getString("description"), null,
                profiles(rs)));
    }

    @Override
    public StoredMapping loadMapping(String name) {
        List<StoredMapping> found = jdbc.query(
            "SELECT m.name, m.description, m.content, " +
            "ARRAY(SELECT p.name FROM statstool_mapping_profile p WHERE p.mapping_name = m.name ORDER BY p.name) AS profiles " +
            "FROM statstool_mapping m WHERE m.name = ?",
            (rs, row) -> {
                try {
                    return new StoredMapping(rs.getString("name"), rs.getString("description"),
                        objectMapper.readValue(rs.getString("content"), Mapping.class),
                        profiles(rs));
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to deserialize mapping '" + name + "'", e);
                }
            }, name);
        return found.isEmpty() ? null : found.get(0);
    }

    public boolean mappingExists(String name) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM statstool_mapping WHERE name = ?", Integer.class, name);
        return n != null && n > 0;
    }

    public void saveMapping(String name, String description, Mapping content) {
        try {
            jdbc.update(
                "INSERT INTO statstool_mapping (name, description, content, updated_at) VALUES (?, ?, ?, NOW()) " +
                "ON CONFLICT (name) DO UPDATE SET description = EXCLUDED.description, " +
                "  content = EXCLUDED.content, updated_at = NOW()",
                name, description, objectMapper.writeValueAsString(content));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RuntimeException("Failed to save mapping '" + name + "'", e);
        }
    }

    /** Deletes the mapping; returns false (and deletes nothing) while profiles still point to it. */
    public boolean deleteMapping(String name) {
        try {
            jdbc.update("DELETE FROM statstool_mapping WHERE name = ?", name);
            return true;
        } catch (DataIntegrityViolationException e) {
            return false;
        }
    }

    private static List<String> profiles(java.sql.ResultSet rs) throws java.sql.SQLException {
        java.sql.Array a = rs.getArray("profiles");
        return a == null ? List.of() : Arrays.asList((String[]) a.getArray());
    }

    // -------------------------------------------------------------------------
    // Named queries
    // -------------------------------------------------------------------------

    @Override
    public Map<String, String> loadNamedQueries() {
        Map<String, String> result = new LinkedHashMap<>();
        jdbc.query(
            "SELECT name, query FROM statstool_named_query ORDER BY name",
            (org.springframework.jdbc.core.RowCallbackHandler)
                rs -> result.put(rs.getString("name"), rs.getString("query")));
        return result;
    }

    public void saveNamedQuery(String name, String query, String description) {
        jdbc.update(
            "INSERT INTO statstool_named_query (name, query, description, updated_at) " +
            "VALUES (?, ?, ?, NOW()) " +
            "ON CONFLICT (name) DO UPDATE SET " +
            "  query = EXCLUDED.query, description = EXCLUDED.description, updated_at = NOW()",
            name, query, description);
    }

    public void deleteNamedQuery(String name) {
        jdbc.update("DELETE FROM statstool_named_query WHERE name = ?", name);
    }
}
