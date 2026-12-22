package com.bkanent.media.client;

import com.bkanent.media.config.MediaAuthorizationProperties;
import com.bkanent.media.config.MediaConfiguration;
import com.bkanent.media.config.MediaIntegrationProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class SiliconFlowImageGenerationClientTest {
    private static final String API = "https://api.siliconflow.cn/v1/images/generations";
    private static final String URL = "https://cdn.example.invalid/file?signature=ab%2Bcd%3D";
    private final MediaIntegrationProperties properties = new MediaIntegrationProperties();
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(MediaConfiguration.class, MediaAuthorizationProperties.class,
                    MockStableDiffusionClient.class, SiliconFlowImageGenerationClient.class);
    private MockRestServiceServer server;
    private SiliconFlowImageGenerationClient client;

    @BeforeEach
    void setUp() {
        var builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        properties.setMode("real");
        client = new SiliconFlowImageGenerationClient(properties, "test-key", builder.build());
    }

    @Test
    void realAndLocalProvidersAreMutuallyExclusive() {
        context.withPropertyValues("media.integration.mode=local", "SYSTEM_IMAGE_API_KEY=")
                .run(ctx -> assertThat(ctx).hasSingleBean(MediaImageGenerationClient.class)
                        .hasSingleBean(MockStableDiffusionClient.class));
        context.withPropertyValues("media.integration.mode=real", "SYSTEM_IMAGE_API_KEY=test-key")
                .run(ctx -> assertThat(ctx).hasSingleBean(MediaImageGenerationClient.class)
                        .hasSingleBean(SiliconFlowImageGenerationClient.class));
    }

    @Test
    void realModeNeverFallsBackToChatOrRetrievalCredentials() {
        context.withPropertyValues("media.integration.mode=real", "SYSTEM_IMAGE_API_KEY=",
                        "SYSTEM_MODEL_API_KEY=chat", "SILICONFLOW_API_KEY=retrieval")
                .run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseMessage(
                        "real media mode requires SYSTEM_IMAGE_API_KEY"));
    }

    @Test
    void sendsKolorsRequestAndPreservesSignedUrlWithoutLeakingAuthorization() throws IOException {
        byte[] png = image("png");
        server.expect(requestTo(API)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer test-key"))
                .andExpect(headerDoesNotExist("X-Enable-Watermark"))
                .andExpect(content().json("""
                        {"model":"Kwai-Kolors/Kolors","prompt":"现代简约客厅，客厅视角",
                         "image_size":"1024x1024","num_inference_steps":20}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess(response(), MediaType.APPLICATION_JSON));
        server.expect(requestTo(URL)).andExpect(method(HttpMethod.GET))
                .andExpect(headerDoesNotExist("Authorization")).andRespond(withSuccess(png, MediaType.IMAGE_PNG));

        var files = client.generateListingImages(101L, "现代简约客厅", List.of("客厅视角"));
        assertThat(files).hasSize(1);
        assertThat(files.get(0).fileName()).isEqualTo("1-客厅视角.png");
        assertThat(files.get(0).content()).isEqualTo(png);
        server.verify();
    }

    @Test
    void usesOneRequestPerAngleAndConvertsJpegToPng() throws IOException {
        properties.setImageSize("960x1280");
        var angles = List.of("阳台", "餐厅");
        for (String angle : angles) {
            server.expect(requestTo(API))
                    .andExpect(content().json("{\"prompt\":\"房产营销图，" + angle + "\",\"image_size\":\"960x1280\"}"))
                    .andRespond(withSuccess(response(), MediaType.APPLICATION_JSON));
            server.expect(requestTo(URL)).andRespond(withSuccess(image("jpeg"), MediaType.IMAGE_JPEG));
        }
        var files = client.generateListingImages(101L, "", angles);
        assertThat(files).extracting(GeneratedMediaFile::fileName).containsExactly("1-阳台.png", "2-餐厅.png");
        for (var file : files) {
            assertThat(file.content()).startsWith((byte) 0x89, (byte) 0x50, (byte) 0x4e, (byte) 0x47);
        }
        server.verify();
    }

    @Test
    void localModeBlocksGeneration() {
        properties.setMode("local");
        assertThatThrownBy(this::generate).isInstanceOf(IllegalStateException.class).hasMessageContaining("real");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"images\":[]}", "{\"images\":[null]}", "{\"images\":[{}]}",
            "{\"images\":[{},{}]}", "{\"data\":[{\"url\":\"https://cdn.example.invalid\"}]}",
            "{\"images\":[{\"url\":\"http://localhost/img\"}]}"})
    void rejectsInvalidResponsesWithoutDownloading(String body) {
        server.expect(requestTo(API)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        assertThatThrownBy(this::generate).isInstanceOf(MediaImageGenerationClient.ProviderFailure.class);
        server.verify();
    }

    @Test
    void lostDownloadDoesNotTriggerAnotherPaidGeneration() {
        server.expect(requestTo(API)).andRespond(withSuccess(response(), MediaType.APPLICATION_JSON));
        server.expect(requestTo(URL)).andRespond(withServerError());
        assertThatThrownBy(this::generate).isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("signature");
        server.verify();
    }

    private void generate() {
        client.generateListingImages(101L, "示意图", List.of("客厅"));
    }

    private static String response() {
        return "{\"images\":[{\"url\":\"" + URL + "\"}],\"timings\":{\"inference\":1.2},\"seed\":1}";
    }

    private static byte[] image(String format) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), format, out);
        return out.toByteArray();
    }
}
