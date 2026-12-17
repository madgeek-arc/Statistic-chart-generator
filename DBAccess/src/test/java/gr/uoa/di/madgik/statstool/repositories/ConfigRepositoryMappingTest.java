package gr.uoa.di.madgik.statstool.repositories;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import gr.uoa.di.madgik.statstool.mapping.domain.Mapping;
import gr.uoa.di.madgik.statstool.mapping.domain.MappingProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Shared mappings: stored once in statstool_mapping, profiles point to them by name. */
@Testcontainers(disabledWithoutDocker = true)
class ConfigRepositoryMappingTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:15");

    private static final ObjectMapper JSON = new ObjectMapper();

    private HikariDataSource ds;
    private ConfigRepository repo;

    @BeforeEach
    void setup() {
        ds = new HikariDataSource();
        ds.setJdbcUrl(pg.getJdbcUrl());
        ds.setUsername(pg.getUsername());
        ds.setPassword(pg.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP TABLE IF EXISTS statstool_mapping_profile");
        jdbc.execute("DROP TABLE IF EXISTS statstool_mapping");
        // The table as the first release created it (mapping_content NOT NULL, no mapping_name), with one profile
        jdbc.execute("CREATE TABLE statstool_mapping_profile (name VARCHAR(100) PRIMARY KEY, description TEXT, " +
                "usage_hint TEXT, shareholders TEXT, complexity INT DEFAULT 0, is_primary BOOLEAN DEFAULT FALSE, " +
                "is_hidden BOOLEAN DEFAULT FALSE, mapping_content TEXT NOT NULL, updated_at TIMESTAMP DEFAULT NOW())");
        jdbc.update("INSERT INTO statstool_mapping_profile (name, mapping_content) VALUES ('old', ?)", mappingJson("old_t"));
        repo = new ConfigRepository(ds, new org.springframework.mock.env.MockEnvironment()); // adds statstool_mapping and mapping_name
    }

    @AfterEach
    void teardown() {
        ds.close();
    }

    private static String mappingJson(String table) {
        return "{\"entities\":[{\"name\":\"result\",\"from\":\"" + table + "\",\"key\":\"id\",\"fields\":[],\"relations\":[]}],\"relations\":[]}";
    }

    private static Mapping mapping(String table) throws Exception {
        return JSON.readValue(mappingJson(table), Mapping.class);
    }

    private static MappingProfile profile(String name, String mappingName, Mapping own) {
        MappingProfile p = new MappingProfile();
        p.setName(name);
        p.setMappingName(mappingName);
        p.setContent(own);
        return p;
    }

    private Map<String, MappingProfile> profiles() {
        return repo.loadProfiles().stream().collect(Collectors.toMap(MappingProfile::getName, Function.identity()));
    }

    private static String from(MappingProfile p) {
        return p.getContent().getEntities().get(0).getFrom();
    }

    @Test
    void ddlIsIdempotent_andOldProfileStillLoads() {
        new ConfigRepository(ds, new org.springframework.mock.env.MockEnvironment());
        MappingProfile old = profiles().get("old");
        assertNull(old.getMappingName());
        assertEquals("old_t", from(old));
    }

    @Test
    void oneMappingChange_reachesEveryProfilePointingToIt() throws Exception {
        repo.saveMapping("monitor", "common monitor schema", mapping("v1"));
        repo.saveProfile(profile("gr_monitor", "monitor", null));
        repo.saveProfile(profile("it_monitor", "monitor", null));
        repo.saveProfile(profile("own", null, mapping("own_t")));

        Map<String, MappingProfile> ps = profiles();
        assertEquals("v1", from(ps.get("gr_monitor")));
        assertEquals("v1", from(ps.get("it_monitor")));
        assertEquals("own_t", from(ps.get("own")));

        repo.saveMapping("monitor", "common monitor schema", mapping("v2"));
        ps = profiles();
        assertEquals("v2", from(ps.get("gr_monitor")));
        assertEquals("v2", from(ps.get("it_monitor")));
        assertEquals("own_t", from(ps.get("own")));

        ConfigRepository.StoredMapping m = repo.loadMapping("monitor");
        assertEquals(List.of("gr_monitor", "it_monitor"), m.profiles());
        assertEquals("v2", m.content().getEntities().get(0).getFrom());
        assertEquals(1, repo.loadMappings().size());
        assertNull(repo.loadMappings().get(0).content());
        assertNull(repo.loadMapping("nope"));
    }

    @Test
    void movingAProfileToASharedMapping_dropsItsOwnCopy_andBack() throws Exception {
        repo.saveMapping("legacy", null, mapping("shared_t"));
        repo.saveProfile(profile("old", "legacy", null));
        assertNull(new JdbcTemplate(ds).queryForObject(
                "SELECT mapping_content FROM statstool_mapping_profile WHERE name = 'old'", String.class));
        assertEquals("shared_t", from(profiles().get("old")));

        repo.saveProfile(profile("old", null, mapping("own_again")));
        MappingProfile old = profiles().get("old");
        assertNull(old.getMappingName());
        assertEquals("own_again", from(old));
    }

    @Test
    void deleteMapping_refusedWhileProfilesPointToIt() throws Exception {
        repo.saveMapping("monitor", null, mapping("v1"));
        repo.saveProfile(profile("gr_monitor", "monitor", null));
        assertFalse(repo.deleteMapping("monitor"));
        assertTrue(repo.mappingExists("monitor"));

        repo.deleteProfile("gr_monitor");
        assertTrue(repo.deleteMapping("monitor"));
        assertFalse(repo.mappingExists("monitor"));
    }

    @Test
    void profileCannotPointToAMissingMapping() {
        assertThrows(RuntimeException.class, () -> repo.saveProfile(profile("p", "missing", null)));
    }
}
