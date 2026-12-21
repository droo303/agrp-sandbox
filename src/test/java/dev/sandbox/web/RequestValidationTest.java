package dev.sandbox.web;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** Invalid requests are answered 400 with the contract's error body. Needs no container runtime. */
@SpringBootTest(properties = {"ANTHROPIC_API_KEY=", "sandbox.instance=test-validation"})
@AutoConfigureMockMvc
class RequestValidationTest {

    @Autowired
    MockMvc mvc;

    @Test
    void invalidRequestsAre400() throws Exception {
        expect400("/executions", "{\"code\":\"\"}", "code");
        expect400("/executions", "{\"code\":\"" + "#".repeat(20_481) + "\"}", "code");
        expect400("/executions", "not json", "not valid JSON");
        expect400("/tasks", "{\"prompt\":\"\"}", "prompt");
        expect400("/tasks", "{}", "prompt");
    }

    @Test
    void codeWithinTheCharacterLimitButOverTheByteLimitIs400() throws Exception {
        expect400("/executions", "{\"code\":\"#" + "é".repeat(10_240) + "\"}", "20481 bytes");
    }

    private void expect400(String path, String body, String message) throws Exception {
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value(containsString(message)));
    }
}
