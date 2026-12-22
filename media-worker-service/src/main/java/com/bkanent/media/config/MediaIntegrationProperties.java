package com.bkanent.media.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 媒体生成的集成模式与硅基流动文生图参数。
 */
@ConfigurationProperties(prefix = "media.integration")
public class MediaIntegrationProperties {

    private String mode = "local";
    private String imageGatewayBaseUrl = "https://api.siliconflow.cn/v1";
    private String imageModel = "Kwai-Kolors/Kolors";
    private String imageSize = "1024x1024";

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public boolean isLocalMode() {
        return "local".equalsIgnoreCase(mode);
    }

    public String getImageGatewayBaseUrl() {
        return imageGatewayBaseUrl;
    }

    public void setImageGatewayBaseUrl(String imageGatewayBaseUrl) {
        this.imageGatewayBaseUrl = imageGatewayBaseUrl;
    }

    public String getImageModel() {
        return imageModel;
    }

    public void setImageModel(String imageModel) {
        this.imageModel = imageModel;
    }

    public String getImageSize() {
        return imageSize;
    }

    public void setImageSize(String imageSize) {
        this.imageSize = imageSize;
    }
}
