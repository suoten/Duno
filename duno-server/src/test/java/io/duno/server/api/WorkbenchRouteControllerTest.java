package io.duno.server.api;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

class WorkbenchRouteControllerTest {
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new WorkbenchRouteController()).build();

    @Test
    void forwardsRootWorkbenchPathToBundledSpa() throws Exception {
        mvc.perform(get("/app"))
                .andExpect(status().isOk())
                .andExpect(view().name("forward:/index.html"));
    }

    @Test
    void forwardsNestedRegisteredRouteToBundledSpa() throws Exception {
        mvc.perform(get("/app/reports/overview"))
                .andExpect(status().isOk())
                .andExpect(view().name("forward:/index.html"));
    }
}
