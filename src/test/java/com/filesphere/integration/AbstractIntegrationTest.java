package com.filesphere.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.filesphere.service.S3Service;
import com.jayway.jsonpath.JsonPath;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Shared setup for integration tests.
 *  - The REAL Spring app, controllers, security filters and JPA run.
 *  - The database is in-memory H2 (see application-test.properties).
 *  - S3Service is a Mockito mock, so NO real AWS calls are ever made.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
abstract class AbstractIntegrationTest {

    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected com.filesphere.repository.UserRepository userRepository;
    @Autowired protected com.filesphere.repository.FileRepository fileRepository;

    @MockBean protected S3Service s3Service;

    /** Registers a brand-new user (unique email) and returns their info + JWT. */
    protected TestUser registerUser(String name) throws Exception {
        String email = "user-" + UUID.randomUUID() + "@test.com";
        String body = objectMapper.writeValueAsString(
                Map.of("name", name, "email", email, "password", "Password123"));

        MvcResult result = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn();

        String json = result.getResponse().getContentAsString();
        return new TestUser(email, JsonPath.read(json, "$.token"), ((Number) JsonPath.read(json, "$.userId")).longValue());
    }

    /** Uploads a small text file as the given user and returns the new file's id. */
    protected long uploadTextFile(TestUser user, String filename, String content) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, "text/plain", content.getBytes());
        MvcResult result = mvc.perform(multipart("/api/files/upload").file(file)
                        .header("Authorization", user.bearer()))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.id")).longValue();
    }

    protected record TestUser(String email, String token, long id) {
        String bearer() {
            return "Bearer " + token;
        }
    }
}
