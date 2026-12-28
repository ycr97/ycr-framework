package com.ycr.framework.apidoc.integration;

import com.ycr.framework.core.model.R;
import com.ycr.framework.data.model.PageResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = ApiDocSchemaIntegrationTest.TestApplication.class)
@AutoConfigureMockMvc
@TestPropertySource(properties = "ycr.api-doc.enabled=true")
class ApiDocSchemaIntegrationTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("开启态应正确生成 R<DTO> 的 OpenAPI Schema")
    void shouldExposeWrappedDtoSchema() throws Exception {
        JsonNode root = fetchApiDocs();
        JsonNode rSchema = resolveSchema(root, getResponseSchema(root, "/test/schema/dto", MediaType.APPLICATION_JSON_VALUE));

        assertEnvelopeFields(rSchema);
        JsonNode dtoSchema = resolveSchema(root, rSchema.at("/properties/data"));
        assertDtoFields(dtoSchema);
    }

    @Test
    @DisplayName("开启态应正确生成 R<PageResult<DTO>> 的分页与列表项 Schema")
    void shouldExposeWrappedPageResultSchema() throws Exception {
        JsonNode root = fetchApiDocs();
        JsonNode rPageSchema = resolveSchema(root, getResponseSchema(root, "/test/schema/page", MediaType.APPLICATION_JSON_VALUE));

        assertEnvelopeFields(rPageSchema);
        JsonNode pageSchema = resolveSchema(root, rPageSchema.at("/properties/data"));
        assertThat(pageSchema.at("/properties/total/type").asString()).isEqualTo("integer");
        assertThat(pageSchema.at("/properties/page/type").asString()).isEqualTo("integer");
        assertThat(pageSchema.at("/properties/size/type").asString()).isEqualTo("integer");

        JsonNode listSchema = resolveSchema(root, pageSchema.at("/properties/list"));
        assertThat(listSchema.at("/type").asString()).isEqualTo("array");

        JsonNode itemSchema = resolveSchema(root, listSchema.at("/items"));
        assertDtoFields(itemSchema);
    }

    @Test
    @DisplayName("text/plain 与 application/octet-stream 原生响应不应被包装")
    void shouldKeepRawTextAndBinaryResponsesUnwrapped() throws Exception {
        JsonNode root = fetchApiDocs();

        JsonNode textSchema = getResponseSchema(root, "/test/schema/text", MediaType.TEXT_PLAIN_VALUE);
        assertThat(textSchema.has("$ref")).isFalse();
        assertThat(textSchema.has("properties")).isFalse();
        assertThat(textSchema.at("/type").asString()).isEqualTo("string");

        JsonNode binarySchema = getResponseSchema(root, "/test/schema/binary", MediaType.APPLICATION_OCTET_STREAM_VALUE);
        assertThat(binarySchema.has("$ref")).isFalse();
        assertThat(binarySchema.has("properties")).isFalse();
        String binaryType = binarySchema.at("/type").asString();
        assertThat(binaryType).isIn("string", "array");
        if ("string".equals(binaryType)) {
            assertThat(binarySchema.at("/format").asString()).isIn("byte", "binary");
        } else {
            assertThat(binarySchema.at("/items/type").asString()).isEqualTo("string");
            assertThat(binarySchema.at("/items/format").asString()).isIn("byte", "binary");
        }
    }

    private JsonNode fetchApiDocs() throws Exception {
        String content = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return jsonMapper.readTree(content);
    }

    private JsonNode getResponseSchema(JsonNode root, String path, String mediaType) {
        String pointer = "/paths/" + escapePointer(path)
                + "/get/responses/200/content/" + escapePointer(mediaType) + "/schema";
        JsonNode schema = root.at(pointer);
        assertThat(schema.isMissingNode()).as("响应 schema 不应缺失: %s", pointer).isFalse();
        return schema;
    }

    private JsonNode resolveSchema(JsonNode root, JsonNode schemaNode) {
        JsonNode current = schemaNode;
        for (int depth = 0; depth < 10 && current.has("$ref"); depth++) {
            String ref = current.get("$ref").asString();
            assertThat(ref).startsWith("#/");
            current = root.at(ref.substring(1));
        }
        assertThat(current.isMissingNode()).isFalse();
        return current;
    }

    private void assertEnvelopeFields(JsonNode rSchema) {
        assertThat(rSchema.at("/properties/code/type").asString()).isEqualTo("string");
        assertThat(rSchema.at("/properties/msg/type").asString()).isEqualTo("string");
        assertThat(rSchema.at("/properties/success/type").asString()).isEqualTo("boolean");
        assertThat(rSchema.at("/properties/timestamp/type").asString()).isEqualTo("integer");
        assertThat(rSchema.at("/properties/data").isMissingNode()).isFalse();
    }

    private void assertDtoFields(JsonNode dtoSchema) {
        assertThat(dtoSchema.at("/properties/id/type").asString()).isEqualTo("integer");
        assertThat(dtoSchema.at("/properties/name/type").asString()).isEqualTo("string");
    }

    private static String escapePointer(String segment) {
        return segment.replace("~", "~0").replace("/", "~1");
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(TestSchemaController.class)
    static class TestApplication {
    }

    @RestController
    @RequestMapping("/test/schema")
    static class TestSchemaController {

        @GetMapping(value = "/dto", produces = MediaType.APPLICATION_JSON_VALUE)
        public R<SampleDto> dto() {
            return null;
        }

        @GetMapping(value = "/page", produces = MediaType.APPLICATION_JSON_VALUE)
        public R<PageResult<SampleDto>> page() {
            return null;
        }

        @GetMapping(value = "/text", produces = MediaType.TEXT_PLAIN_VALUE)
        public String plainText() {
            return null;
        }

        @GetMapping(value = "/binary", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
        public byte[] binary() {
            return null;
        }
    }

    static class SampleDto {

        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }
}
