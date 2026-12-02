package it.gov.innovazione.ndc.config;

import it.gov.innovazione.ndc.controller.DashboardController;
import it.gov.innovazione.ndc.controller.DateParserService;
import it.gov.innovazione.ndc.service.DashboardService;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Gli aggregati della dashboard sono pubblici in lettura (li usa il sito pubblico),
 * {@code raw-data} e i metodi diversi da GET/HEAD restano protetti.
 */
@WebMvcTest(controllers = DashboardController.class)
@Import(SecurityConfiguration.class)
@TestPropertySource(properties = {
    "harvester.auth.user=test-user",
    "harvester.auth.password=test-password"
})
class DashboardEndpointsSecurityMvcTest {

    private static final String RAW_DATA = "/dashboard/raw-data";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DashboardService dashboardService;
    @MockitoBean
    private DateParserService dateParserService;

    void assertAggregateIsPublic(String path) throws Exception {
        mockMvc.perform(get(path)).andExpect(status().isOk());
        mockMvc.perform(head(path)).andExpect(status().isOk());
    }

    void assertAggregateIsReadOnly(String path) throws Exception {
        mockMvc.perform(post(path)).andExpect(status().isUnauthorized());
        mockMvc.perform(delete(path)).andExpect(status().isUnauthorized());
    }

    void assertRawDataIsProtected() throws Exception {
        mockMvc.perform(get(RAW_DATA).accept(MediaType.APPLICATION_JSON)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(RAW_DATA).accept("text/csv")).andExpect(status().isUnauthorized());
        mockMvc.perform(head(RAW_DATA)).andExpect(status().isUnauthorized());
    }

    @Nested
    @TestPropertySource(properties = {
        "harvester.security.basic.enabled=true",
        "harvester.security.oauth2.enabled=false"
    })
    class BasicOnly {

        @ParameterizedTest
        @ValueSource(strings = {"/dashboard/aggregated-count-data", "/dashboard/aggregated-time-data"})
        void anonymousCanReadAggregates(String path) throws Exception {
            assertAggregateIsPublic(path);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/dashboard/aggregated-count-data", "/dashboard/aggregated-time-data"})
        void anonymousCannotWriteAggregates(String path) throws Exception {
            assertAggregateIsReadOnly(path);
        }

        @Test
        void anonymousCannotReadRawData() throws Exception {
            assertRawDataIsProtected();
        }

        @Test
        void harvesterCanReadRawData() throws Exception {
            mockMvc.perform(get(RAW_DATA).with(httpBasic("test-user", "test-password")))
                    .andExpect(status().isOk());
        }
    }

    @Nested
    @TestPropertySource(properties = {
        "harvester.security.basic.enabled=true",
        "harvester.security.oauth2.enabled=true",
        "harvester.security.oauth2.issuer-uri=http://localhost:0/realms/test"
    })
    class BasicAndOauth2 {

        @ParameterizedTest
        @ValueSource(strings = {"/dashboard/aggregated-count-data", "/dashboard/aggregated-time-data"})
        void anonymousCanReadAggregates(String path) throws Exception {
            assertAggregateIsPublic(path);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/dashboard/aggregated-count-data", "/dashboard/aggregated-time-data"})
        void anonymousCannotWriteAggregates(String path) throws Exception {
            assertAggregateIsReadOnly(path);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/dashboard/aggregated-count-data", "/dashboard/aggregated-time-data"})
        void viewerCanStillReadAggregates(String path) throws Exception {
            mockMvc.perform(get(path).with(jwt().authorities(new SimpleGrantedAuthority("ROLE_NDC_VIEWER"))))
                    .andExpect(status().isOk());
        }

        @Test
        void anonymousCannotReadRawData() throws Exception {
            assertRawDataIsProtected();
        }

        @Test
        void viewerCanReadRawData() throws Exception {
            mockMvc.perform(get(RAW_DATA).with(jwt().authorities(new SimpleGrantedAuthority("ROLE_NDC_VIEWER"))))
                    .andExpect(status().isOk());
        }

        @Test
        void serviceCannotReadRawData() throws Exception {
            mockMvc.perform(get(RAW_DATA).with(jwt().authorities(new SimpleGrantedAuthority("ROLE_NDC_SERVICE"))))
                    .andExpect(status().isForbidden());
        }
    }
}
