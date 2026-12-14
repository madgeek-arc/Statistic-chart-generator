package gr.uoa.di.madgik.statstool.controllers;

import gr.uoa.di.madgik.statstool.config.DataSourceProperty;
import gr.uoa.di.madgik.statstool.config.DynamicDataSourceRegistry;
import gr.uoa.di.madgik.statstool.mapping.Mapper;
import gr.uoa.di.madgik.statstool.mapping.domain.Mapping;
import gr.uoa.di.madgik.statstool.mapping.domain.MappingProfile;
import gr.uoa.di.madgik.statstool.repositories.ConfigRepository;
import gr.uoa.di.madgik.statstool.repositories.ConfigSource;
import gr.uoa.di.madgik.statstool.repositories.NamedQueryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * REST API for the dynamic configuration. When it is stored in the config-db, all mutating endpoints take effect
 * immediately without a restart:
 *   - Datasource changes:    new HikariCP pool is opened / old one closed
 *   - Profile / mapping / query changes: in-memory caches are reloaded
 *
 * Mappings: a mapping (statstool_mapping) is stored once and profiles point to it by name ("mapping"), so one
 * PUT /config/mappings/{name} changes every profile that uses it. A profile can instead keep its own copy
 * ("mappingContent"), as all profiles did before shared mappings.
 *
 * When the configuration is read from files, the read and reload endpoints work and the mutating ones
 * answer 409 Conflict.
 *
 * Security: protected by OIDC JWT (see SecurityConfig).
 *   GET  /config/**  → authenticated
 *   POST/PUT/DELETE  → ADMIN role required
 */
@RestController
@RequestMapping("/config")
public class ConfigController {

    @Autowired private ConfigSource configSource;
    @Autowired private ObjectProvider<ConfigRepository> configRepository;
    @Autowired private DynamicDataSourceRegistry registry;
    @Autowired private Mapper mapper;
    @Autowired private NamedQueryRepository namedQueryRepository;

    // =========================================================================
    // Datasources
    // =========================================================================

    @GetMapping("/datasources")
    public List<DatasourceView> listDatasources() {
        return configSource.loadDatasources().stream()
            .map(DatasourceView::from)
            .toList();
    }

    @GetMapping("/datasources/active")
    public Set<String> activeIds() {
        return registry.getIds();
    }

    @PostMapping("/datasources")
    public ResponseEntity<String> createDatasource(@RequestBody DataSourceProperty props) {
        return saveDatasource(props);
    }

    @PutMapping("/datasources/{id}")
    public ResponseEntity<String> updateDatasource(
            @PathVariable String id, @RequestBody DataSourceProperty props) {
        props.setId(id);
        return saveDatasource(props);
    }

    /** Stores the datasource only once a pool can be built for it, so a bad entry never reaches startup. */
    private ResponseEntity<String> saveDatasource(DataSourceProperty props) {
        ConfigRepository repo = writable();
        try {
            registry.validate(props);
        } catch (IllegalStateException e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        }
        repo.saveDatasource(props);
        registry.register(props); // closes the old pool, if any, and opens the new one
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/datasources/{id}")
    public ResponseEntity<Void> deleteDatasource(@PathVariable String id) {
        writable().deleteDatasource(id);
        registry.deregister(id);
        return ResponseEntity.ok().build();
    }

    // =========================================================================
    // Mapping profiles
    // =========================================================================

    @GetMapping("/profiles")
    public List<ProfileMetaView> listProfiles() {
        return configSource.loadProfiles().stream()
            .map(ProfileMetaView::from)
            .toList();
    }

    @GetMapping("/profiles/{name}")
    public ResponseEntity<MappingProfile> getProfile(@PathVariable String name) {
        return configSource.loadProfiles().stream()
            .filter(p -> p.getName().equals(name))
            .findFirst()
            .map(ResponseEntity::ok)
            .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/profiles")
    public ResponseEntity<String> createProfile(@RequestBody ProfileRequest req) {
        return saveProfile(req);
    }

    @PutMapping("/profiles/{name}")
    public ResponseEntity<String> updateProfile(
            @PathVariable String name, @RequestBody ProfileRequest req) {
        req.name = name;
        return saveProfile(req);
    }

    private ResponseEntity<String> saveProfile(ProfileRequest req) {
        ConfigRepository repo = writable();
        String error = req.validate();
        if (error == null && req.mapping != null && !repo.mappingExists(req.mapping)) {
            error = "no mapping named '" + req.mapping + "' (create it with POST /config/mappings)";
        }
        if (error != null) return ResponseEntity.badRequest().body(error);
        repo.saveProfile(req.toMappingProfile());
        mapper.reload();
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/profiles/{name}")
    public ResponseEntity<Void> deleteProfile(@PathVariable String name) {
        writable().deleteProfile(name);
        mapper.reload();
        return ResponseEntity.ok().build();
    }

    @PostMapping("/profiles/reload")
    public ResponseEntity<Void> reloadProfiles() {
        mapper.reload();
        return ResponseEntity.ok().build();
    }

    // =========================================================================
    // Shared mappings
    // =========================================================================

    /** Mappings with the profiles that point to each (no content). */
    @GetMapping("/mappings")
    public List<ConfigSource.StoredMapping> listMappings() {
        return configSource.loadMappings();
    }

    @GetMapping("/mappings/{name}")
    public ResponseEntity<ConfigSource.StoredMapping> getMapping(@PathVariable String name) {
        ConfigSource.StoredMapping m = configSource.loadMapping(name);
        return m != null ? ResponseEntity.ok(m) : ResponseEntity.notFound().build();
    }

    @PostMapping("/mappings")
    public ResponseEntity<String> createMapping(@RequestBody MappingRequest req) {
        return saveMapping(req.name(), req);
    }

    /** Replaces the mapping; every profile that points to it uses the new content after the reload. */
    @PutMapping("/mappings/{name}")
    public ResponseEntity<String> updateMapping(@PathVariable String name, @RequestBody MappingRequest req) {
        return saveMapping(name, req);
    }

    private ResponseEntity<String> saveMapping(String name, MappingRequest req) {
        ConfigRepository repo = writable();
        if (name == null || name.isBlank()) return ResponseEntity.badRequest().body("name is required");
        if (req.content() == null) return ResponseEntity.badRequest().body("content is required");
        repo.saveMapping(name, req.description(), req.content());
        mapper.reload();
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/mappings/{name}")
    public ResponseEntity<String> deleteMapping(@PathVariable String name) {
        if (!writable().deleteMapping(name)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body("profiles still point to mapping '" + name + "'");
        }
        return ResponseEntity.ok().build();
    }

    // =========================================================================
    // Named queries
    // =========================================================================

    @GetMapping("/queries")
    public Map<String, String> listQueries() {
        return configSource.loadNamedQueries();
    }

    @GetMapping("/queries/{name}")
    public ResponseEntity<String> getQuery(@PathVariable String name) {
        Map<String, String> all = configSource.loadNamedQueries();
        String q = all.get(name);
        return q != null ? ResponseEntity.ok(q) : ResponseEntity.notFound().build();
    }

    @PostMapping("/queries")
    public ResponseEntity<Void> createQuery(@RequestBody NamedQueryRequest req) {
        writable().saveNamedQuery(req.name(), req.query(), req.description());
        namedQueryRepository.reload();
        return ResponseEntity.ok().build();
    }

    @PutMapping("/queries/{name}")
    public ResponseEntity<Void> updateQuery(
            @PathVariable String name, @RequestBody NamedQueryRequest req) {
        writable().saveNamedQuery(name, req.query(), req.description());
        namedQueryRepository.reload();
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/queries/{name}")
    public ResponseEntity<Void> deleteQuery(@PathVariable String name) {
        writable().deleteNamedQuery(name);
        namedQueryRepository.reload();
        return ResponseEntity.ok().build();
    }

    @PostMapping("/queries/reload")
    public ResponseEntity<Void> reloadQueries() {
        namedQueryRepository.reload();
        return ResponseEntity.ok().build();
    }

    /** The database-backed store, for mutations; throws when the configuration is read from files. */
    private ConfigRepository writable() {
        ConfigRepository repo = configRepository.getIfAvailable();
        if (repo == null) {
            throw new ReadOnlyConfigException();
        }
        return repo;
    }

    static class ReadOnlyConfigException extends RuntimeException {}

    @ExceptionHandler(ReadOnlyConfigException.class)
    public ResponseEntity<String> readOnlyConfig() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
            "The configuration is read from files; edit the files and redeploy, or call the reload endpoint.");
    }

    // =========================================================================
    // DTOs
    // =========================================================================

    /** Datasource view that never exposes the password. */
    public record DatasourceView(
        String id, String url, String driverClass,
        String username, int maxPoolSize, int connTimeoutMs, String connectionInitSql) {

        static DatasourceView from(DataSourceProperty p) {
            return new DatasourceView(
                p.getId(), p.getUrl(), p.getDriverClassName(),
                p.getUsername(), p.getMaxPoolSize(), p.getConnTimeoutMs(), p.getConnectionInitSql());
        }
    }

    /** Profile list entry — metadata only, no large mapping content. mapping: shared mapping name, null for own copy. */
    public record ProfileMetaView(
        String name, String description, String usage,
        List<String> shareholders, int complexity,
        boolean primary, boolean hidden, String mapping) {

        static ProfileMetaView from(MappingProfile p) {
            return new ProfileMetaView(
                p.getName(), p.getDescription(), p.getUsage(),
                p.getShareholders(), p.getComplexity(),
                p.isPrimary(), p.isHidden(), p.getMappingName());
        }
    }

    /** Request body for creating / updating a mapping profile. */
    public static class ProfileRequest {
        public String name;
        public String description;
        public String usage;
        public List<String> shareholders;
        public int complexity;
        public boolean primary;
        public boolean hidden;
        /** Name of a shared mapping; give this or mappingContent, not both. */
        public String mapping;
        public Mapping mappingContent;

        /** Returns an error message, or null when the body is valid. */
        String validate() {
            if (name == null || name.isBlank()) return "name is required";
            if ((mapping == null) == (mappingContent == null)) return "give exactly one of mapping, mappingContent";
            return null;
        }

        MappingProfile toMappingProfile() {
            MappingProfile p = new MappingProfile();
            p.setName(name);
            p.setDescription(description);
            p.setUsage(usage);
            p.setShareholders(shareholders);
            p.setComplexity(complexity);
            p.setPrimary(primary);
            p.setHidden(hidden);
            p.setMappingName(mapping);
            p.setContent(mapping == null ? mappingContent : null);
            return p;
        }
    }

    /** Request body for creating / updating a shared mapping (name is taken from the path on PUT). */
    public record MappingRequest(String name, String description, Mapping content) {}

    /** Request body for creating / updating a named query. */
    public record NamedQueryRequest(String name, String query, String description) {}
}
