package com.bkanent.media.client;

import com.bkanent.media.config.MediaIntegrationProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 硅基流动 Kolors 文生图。每个视角发一次请求，立即下载临时链接交给原有存储流程。 */
@Component
@ConditionalOnProperty(prefix = "media.integration", name = "mode", havingValue = "real")
public class SiliconFlowImageGenerationClient implements MediaImageGenerationClient {

    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    private final MediaIntegrationProperties properties;
    private final URI endpoint;
    private final String apiKey;
    private final RestClient client;

    @Autowired
    public SiliconFlowImageGenerationClient(MediaIntegrationProperties properties,
                                            @Value("${SYSTEM_IMAGE_API_KEY:}") String apiKey) {
        this(properties, apiKey, createClient());
    }

    SiliconFlowImageGenerationClient(MediaIntegrationProperties properties, String apiKey, RestClient client) {
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("real media mode requires SYSTEM_IMAGE_API_KEY");
        }
        if (!StringUtils.hasText(properties.getImageModel()) || !StringUtils.hasText(properties.getImageSize())) {
            throw new IllegalStateException("real media mode requires image-model and image-size");
        }
        String base = properties.getImageGatewayBaseUrl();
        if (!StringUtils.hasText(base)) {
            throw new IllegalStateException("real media mode requires image-gateway-base-url");
        }
        this.endpoint = httpsUri(base.replaceFirst("/+$", "") + "/images/generations");
        this.properties = properties;
        this.apiKey = apiKey;
        this.client = client;
    }

    private static RestClient createClient() {
        // 禁止重定向，生图凭据仅随原始 POST 发送。
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(120));
        return RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public List<GeneratedMediaFile> generateListingImages(Long listingId, String prompt, List<String> angles) {
        if (!"real".equalsIgnoreCase(properties.getMode())) {
            throw new IllegalStateException("SiliconFlow image generation requires real media mode");
        }
        List<GeneratedMediaFile> files = new ArrayList<>();
        for (String angle : angles) {
            String text = (StringUtils.hasText(prompt) ? prompt : "房产营销图") + "，" + angle;
            String name = angle == null ? "default" : angle.replaceAll("[^\\p{IsHan}a-zA-Z0-9]+", "-");
            try {
                files.add(new GeneratedMediaFile((files.size() + 1) + "-" + name + ".png", generateOne(text)));
            } catch (RestClientException failure) {
                // 通信异常不能证明未生成。保留消费端的结果未知语义，避免再次计费或输出签名地址。
                throw new IllegalStateException("SiliconFlow image generation outcome is unconfirmed");
            }
        }
        return files;
    }

    private byte[] generateOne(String prompt) {
        ImageResponse response = client.post().uri(endpoint)
                .contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(apiKey))
                .body(Map.of("model", properties.getImageModel(), "prompt", prompt,
                        "image_size", properties.getImageSize(), "num_inference_steps", 20))
                .retrieve()
                .body(ImageResponse.class);
        if (response == null || response.images() == null || response.images().size() != 1
                || response.images().get(0) == null || !StringUtils.hasText(response.images().get(0).url())) {
            throw new ProviderFailure("SiliconFlow must return exactly one image URL");
        }
        // 直接使用已签名的 URI，避免再次转义查询串；下载请求不带生图密钥。
        URI image = httpsUri(response.images().get(0).url());
        return client.get().uri(image).exchange((request, result) -> {
            if (!result.getStatusCode().is2xxSuccessful()) {
                throw new IllegalStateException("SiliconFlow image download unconfirmed");
            }
            byte[] bytes = result.getBody().readNBytes(MAX_IMAGE_BYTES + 1);
            if (bytes.length == 0 || bytes.length > MAX_IMAGE_BYTES) {
                throw new ProviderFailure("Invalid image length");
            }
            return asPng(bytes);
        });
    }

    private static URI httpsUri(String url) {
        try {
            URI uri = URI.create(url);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // 签名链接可能包含临时凭据，不保留原始异常中的地址。
        }
        throw new ProviderFailure("Expected an HTTPS image endpoint");
    }

    private static byte[] asPng(byte[] bytes) {
        // 消费端对象路径和 MinIO 类型固定为 PNG；保留原始 PNG，其他可解码图片转码后再计算摘要。
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new ProviderFailure("Unsupported image content");
            }
            var reader = readers.next();
            try {
                reader.setInput(input);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > 4096L * 4096) {
                    throw new ProviderFailure("Image dimensions exceed limit");
                }
                var image = reader.read(0);
                if ("png".equalsIgnoreCase(reader.getFormatName())) {
                    return bytes;
                }
                var output = new ByteArrayOutputStream();
                if (!ImageIO.write(image, "png", output) || output.size() > MAX_IMAGE_BYTES) {
                    throw new ProviderFailure("Cannot encode image as PNG");
                }
                return output.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (IOException failure) {
            throw new ProviderFailure("Invalid image content", failure);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ImageResponse(List<ImageItem> images) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ImageItem(String url) {}
}
