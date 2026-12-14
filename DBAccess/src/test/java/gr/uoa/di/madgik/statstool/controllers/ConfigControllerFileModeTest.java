package gr.uoa.di.madgik.statstool.controllers;

import gr.uoa.di.madgik.statstool.repositories.ConfigRepository;
import gr.uoa.di.madgik.statstool.repositories.ConfigSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** With file-based configuration (no ConfigRepository bean), reads work and writes answer 409. */
class ConfigControllerFileModeTest {

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ConfigSource source = mock(ConfigSource.class);
        when(source.loadNamedQueries()).thenReturn(Map.of("q1", "select 1"));
        ConfigController controller = new ConfigController();
        ReflectionTestUtils.setField(controller, "configSource", source);
        ReflectionTestUtils.setField(controller, "configRepository",
            new StaticListableBeanFactory().getBeanProvider(ConfigRepository.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void readsComeFromTheSource() throws Exception {
        mvc.perform(get("/config/queries/q1")).andExpect(status().isOk()).andExpect(content().string("select 1"));
    }

    @Test
    void writesAreRefused() throws Exception {
        mvc.perform(put("/config/queries/q1").contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"select 2\"}"))
            .andExpect(status().isConflict())
            .andExpect(content().string(org.hamcrest.Matchers.containsString("read from files")));
        mvc.perform(put("/config/profiles/p").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isConflict());
        mvc.perform(delete("/config/datasources/x")).andExpect(status().isConflict());
    }
}
