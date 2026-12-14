package gr.uoa.di.madgik.statstool.controllers;

import gr.uoa.di.madgik.statstool.config.DataSourceProperty;
import gr.uoa.di.madgik.statstool.config.DynamicDataSourceRegistry;
import gr.uoa.di.madgik.statstool.repositories.ConfigRepository;
import gr.uoa.di.madgik.statstool.repositories.ConfigSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A datasource is stored only when a pool can be built for it. */
class ConfigControllerDatasourceTest {

    private final DynamicDataSourceRegistry registry = new DynamicDataSourceRegistry();
    private ConfigRepository repo;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        repo = mock(ConfigRepository.class);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("configRepository", repo);
        ConfigController controller = new ConfigController();
        ReflectionTestUtils.setField(controller, "configSource", mock(ConfigSource.class));
        ReflectionTestUtils.setField(controller, "configRepository", beans.getBeanProvider(ConfigRepository.class));
        ReflectionTestUtils.setField(controller, "registry", registry);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach
    void tearDown() {
        registry.getIds().forEach(registry::deregister);
    }

    private static String body(String driver) {
        return "{\"id\":\"x.public\",\"url\":\"jdbc:postgresql://localhost:5432/x\",\"driverClassName\":\"" + driver + "\"}";
    }

    @Test
    void missingDriverIsRejectedAndNotStored() throws Exception {
        mvc.perform(post("/config/datasources").contentType(MediaType.APPLICATION_JSON).content(body("com.example.Missing")))
            .andExpect(status().isBadRequest())
            .andExpect(content().string(containsString("com.example.Missing")));
        mvc.perform(put("/config/datasources/x.public").contentType(MediaType.APPLICATION_JSON).content(body("com.example.Missing")))
            .andExpect(status().isBadRequest());

        verify(repo, never()).saveDatasource(any(DataSourceProperty.class));
        org.junit.jupiter.api.Assertions.assertTrue(registry.getIds().isEmpty());
    }

    @Test
    void validDatasourceIsStoredAndRegistered() throws Exception {
        mvc.perform(post("/config/datasources").contentType(MediaType.APPLICATION_JSON).content(body("org.postgresql.Driver")))
            .andExpect(status().isOk());

        verify(repo).saveDatasource(any(DataSourceProperty.class));
        org.junit.jupiter.api.Assertions.assertTrue(registry.getIds().contains("x.public"));
    }
}
